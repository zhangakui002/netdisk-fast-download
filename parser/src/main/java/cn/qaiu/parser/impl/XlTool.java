package cn.qaiu.parser.impl;

import cn.qaiu.entity.FileInfo;
import cn.qaiu.entity.ShareLinkInfo;
import cn.qaiu.parser.PanBase;
import cn.qaiu.parser.TokenCache;
import cn.qaiu.util.CommonUtils;
import cn.qaiu.util.DateTimeUtils;
import cn.qaiu.util.FileSizeConverter;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
import org.apache.commons.lang3.StringUtils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <a href="https://pan.xunlei.com/">迅雷云盘</a> 分享链接解析。
 * <p>
 * 支持的链接：https://pan.xunlei.com/s/{shareId}?pwd=xxxx
 * <ol>
 *     <li>POST xluser-ssl.xunlei.com/v1/shield/captcha/init 换取 captcha_token（meta 带网页版 captcha_sign）；</li>
 *     <li>GET api-pan.xunlei.com/drive/v1/share 校验提取码、拿 pass_code_token 和根目录文件；</li>
 *     <li>GET /drive/v1/share/detail 列子目录；</li>
 *     <li>GET /drive/v1/share/file_info 取 web_content_link（下载一般需要登录）。</li>
 * </ol>
 * 认证配置（任选其一）：
 * <ul>
 *     <li>{@code auths.xl.refresh_token}：网页版登录后 localStorage 里的 refresh_token，自动换 access_token；</li>
 *     <li>{@code auths.xl.token}：access_token（不带 Bearer），过期需手动更新。</li>
 * </ul>
 * </p>
 */
public class XlTool extends PanBase {

    static final String API = "https://api-pan.xunlei.com/drive/v1";
    static final String USER_API = "https://xluser-ssl.xunlei.com/v1";
    /** 迅雷云盘网页版 client_id */
    static final String CLIENT_ID = "Xqp0kJBXWhwaTpB6";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    static final String FOLDER = "drive#folder";
    /** 网页版 captcha_sign 参数（pan.xunlei.com 前端 1.93.50） */
    static final String PACKAGE_NAME = "pan.xunlei.com";
    static final String CLIENT_VERSION = "1.93.50";
    static final String ALG_VERSION = "1";
    static final String[] SIGN_SALTS = {
            "Pqnn5ANc4+5Wn+NCG/P21Pu9uq", "CjSfeCDNopsr//vhTzNSUhVY", "CQ3dg",
            "sLB1oTWNSfBXrPYjlfOD7HTJDQ", "8Rptb8YMdvNsLEwANF", "JpZeJBs0W25XU2jgfBw+",
            "wx5SzFGK+1ZG3MitSyG+87h7FPq", "Ow+ZDHStLgX1bUcs19hMn0I", "kOd5pE2n1Kcz1VPx9gzOasi1I",
            "dz4z5sgt7hEgSrPfOS8", "wa", "s/nEj4sYGgHijtqTS3YJa/o", "DnJ7X", "/Glg2"
    };
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 50;

    private final String deviceId;
    private String shareId;
    private String passCodeToken = "";
    private String accessToken;
    private String userId = "0";

    public XlTool(ShareLinkInfo shareLinkInfo) {
        super(shareLinkInfo);
        this.deviceId = deviceIdFor(shareLinkInfo.getShareKey());
    }

    // ===================== 入口 =====================

    @Override
    public Future<String> parse() {
        prepare()
                .compose(v -> listRoot())
                .compose(files -> {
                    JsonObject target = pickSingleFile(files);
                    if (target == null) {
                        return Future.failedFuture("该分享包含多个文件或文件夹，请使用文件列表接口（/v2/getFileList）选择文件下载");
                    }
                    shareLinkInfo.getOtherParam().put("fileInfo", toFileInfo(target));
                    String direct = extractDownloadUrl(target);
                    if (direct != null) {
                        return Future.succeededFuture(direct);
                    }
                    return fileInfoLink(target.getString("id"));
                })
                .onSuccess(this::complete)
                .onFailure(t -> fail(t, "迅雷云盘解析失败"));
        return future();
    }

    @Override
    public Future<List<FileInfo>> parseFileList() {
        String dirId = (String) shareLinkInfo.getOtherParam().get("dirId");
        return prepare()
                .compose(v -> listRoot())
                .compose(root -> {
                    if (StringUtils.isBlank(dirId) || "0".equals(dirId)) {
                        return Future.succeededFuture(root);
                    }
                    return listDetail(dirId, "", new ArrayList<>(), 0);
                })
                .map(files -> {
                    List<FileInfo> result = new ArrayList<>();
                    for (JsonObject f : files) {
                        result.add(toFileInfo(f));
                    }
                    return result;
                });
    }

    @Override
    public Future<String> parseById() {
        JsonObject paramJson = (JsonObject) shareLinkInfo.getOtherParam().get("paramJson");
        if (paramJson == null) {
            return Future.failedFuture("缺少必要的参数");
        }
        String fileId = paramJson.getString("file_id");
        shareId = paramJson.getString("share_id");
        String passCode = paramJson.getString("pass_code", "");
        if (StringUtils.isAnyBlank(fileId, shareId)) {
            return Future.failedFuture("缺少必要的参数: share_id/file_id");
        }
        shareLinkInfo.getOtherParam().put("fileName", paramJson.getString("fileName", ""));
        // pass_code_token 有时效，重新校验一次提取码
        return loadAccessToken()
                .compose(v -> requestShare(passCode, ""))
                .compose(json -> fileInfoLink(fileId))
                .onSuccess(url -> shareLinkInfo.getOtherParam().put("downloadUrl", url));
    }

    // ===================== 认证 =====================

    private MultiMap auths() {
        Object authsObj = shareLinkInfo.getOtherParam().get("auths");
        return authsObj instanceof MultiMap m ? m : null;
    }

    private Future<Void> prepare() {
        shareId = shareLinkInfo.getShareKey();
        if (StringUtils.isBlank(shareId)) {
            return Future.failedFuture("分享链接无效");
        }
        return loadAccessToken();
    }

    /**
     * 有 refresh_token 时换取 access_token（缓存到过期前 5 分钟）；否则用 token 字段；都没有则匿名。
     */
    private Future<Void> loadAccessToken() {
        MultiMap auths = auths();
        if (auths == null) {
            return Future.succeededFuture();
        }
        String refreshToken = StringUtils.trimToNull(auths.get("refresh_token"));
        String token = stripBearer(StringUtils.trimToNull(auths.get("token")));
        if (refreshToken == null) {
            accessToken = token;
            return Future.succeededFuture();
        }
        String cacheKey = TokenCache.key("xl", refreshToken.substring(0, Math.min(16, refreshToken.length())));
        String cached = TokenCache.getToken(cacheKey);
        if (cached != null && !TokenCache.isExpired(cacheKey)) {
            accessToken = cached;
            userId = StringUtils.defaultIfBlank(TokenCache.getExtra(cacheKey + "#uid"), "0");
            return Future.succeededFuture();
        }
        String effectiveRefresh = StringUtils.defaultIfBlank(TokenCache.getExtra(cacheKey), refreshToken);
        JsonObject body = new JsonObject()
                .put("client_id", CLIENT_ID)
                .put("grant_type", "refresh_token")
                .put("refresh_token", effectiveRefresh);
        return client.postAbs(USER_API + "/auth/token")
                .putHeader("User-Agent", UA)
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(body)
                .compose(res -> {
                    JsonObject json = asJson(res);
                    String at = json.getString("access_token");
                    if (StringUtils.isBlank(at)) {
                        if (token != null) {
                            accessToken = token;
                            return Future.<Void>succeededFuture();
                        }
                        return Future.failedFuture("迅雷 refresh_token 无效或已过期，请重新登录获取: "
                                + json.getString("error_description", json.encode()));
                    }
                    accessToken = at;
                    if (StringUtils.isNotBlank(json.getString("sub"))) {
                        userId = json.getString("sub");
                        TokenCache.putExtra(cacheKey + "#uid", userId);
                    }
                    long expiresIn = json.getLong("expires_in", 3600L);
                    TokenCache.putToken(cacheKey, at);
                    TokenCache.putExpire(cacheKey, System.currentTimeMillis() + Math.max(60, expiresIn - 300) * 1000L);
                    String newRefresh = json.getString("refresh_token");
                    if (StringUtils.isNotBlank(newRefresh)) {
                        // refresh_token 会轮换：进程内记住最新值，同时回写 auths
                        TokenCache.putExtra(cacheKey, newRefresh);
                        auths.set("refresh_token_latest", newRefresh);
                    }
                    return Future.<Void>succeededFuture();
                });
    }

    static String stripBearer(String token) {
        if (token == null) {
            return null;
        }
        return token.regionMatches(true, 0, "Bearer ", 0, 7) ? token.substring(7).trim() : token;
    }

    /**
     * 网页版 captcha_sign：algVersion + "." + 对 (clientId + clientVersion + packageName + deviceId + timestamp)
     * 依次拼接盐值做 MD5。
     */
    static String captchaSign(String deviceId, String timestamp) {
        String w = CLIENT_ID + CLIENT_VERSION + PACKAGE_NAME + deviceId + timestamp;
        for (String salt : SIGN_SALTS) {
            w = md5Hex(w + salt);
        }
        return ALG_VERSION + "." + w;
    }

    static String md5Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 换 captcha_token。action 形如 "get:/drive/v1/share"。
     */
    private Future<String> captchaToken(String action) {
        String timestamp = String.valueOf(System.currentTimeMillis());
        JsonObject meta = new JsonObject()
                .put("package_name", PACKAGE_NAME)
                .put("client_version", CLIENT_VERSION)
                .put("captcha_sign", captchaSign(deviceId, timestamp))
                .put("timestamp", timestamp)
                .put("user_id", userId);
        JsonObject body = new JsonObject()
                .put("client_id", CLIENT_ID)
                .put("action", action)
                .put("device_id", deviceId)
                .put("captcha_token", "")
                .put("meta", meta);
        return client.postAbs(USER_API + "/shield/captcha/init")
                .putHeader("User-Agent", UA)
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(body)
                .compose(res -> {
                    JsonObject json = asJson(res);
                    String token = json.getString("captcha_token");
                    if (StringUtils.isBlank(token)) {
                        return Future.failedFuture("迅雷验证码令牌获取失败: "
                                + json.getString("error_description", json.encode()));
                    }
                    return Future.succeededFuture(token);
                });
    }

    private HttpRequest<Buffer> apiGet(String url, String captcha) {
        HttpRequest<Buffer> req = client.getAbs(url)
                .putHeader("User-Agent", UA)
                .putHeader("x-client-id", CLIENT_ID)
                .putHeader("x-device-id", deviceId)
                .putHeader("x-captcha-token", captcha)
                .putHeader("Referer", "https://pan.xunlei.com/")
                .putHeader("Origin", "https://pan.xunlei.com");
        if (StringUtils.isNotBlank(accessToken)) {
            req.putHeader("Authorization", "Bearer " + accessToken);
        }
        return req;
    }

    // ===================== 列表 =====================

    private Future<JsonObject> requestShare(String passCode, String pageToken) {
        String url = API + "/share?share_id=" + enc(shareId)
                + "&pass_code=" + enc(passCode)
                + "&limit=" + PAGE_SIZE
                + "&pass_code_token=" + enc(passCodeToken)
                + "&page_token=" + enc(pageToken)
                + "&thumbnail_size=SIZE_SMALL";
        return captchaToken("get:/drive/v1/share")
                .compose(captcha -> apiGet(url, captcha).send())
                .compose(res -> {
                    JsonObject json = asJson(res);
                    String err = errorOf(json);
                    if (err != null) {
                        return Future.failedFuture(err);
                    }
                    String status = json.getString("share_status", "OK");
                    if (!"OK".equalsIgnoreCase(status)) {
                        return Future.failedFuture(shareStatusMessage(status, json.getString("share_status_text")));
                    }
                    passCodeToken = json.getString("pass_code_token", passCodeToken);
                    return Future.succeededFuture(json);
                });
    }

    private Future<List<JsonObject>> listRoot() {
        String passCode = StringUtils.trimToEmpty(shareLinkInfo.getSharePassword());
        if ("-".equals(passCode)) {
            passCode = "";
        }
        return listRootPage(passCode, "", new ArrayList<>(), 0);
    }

    private Future<List<JsonObject>> listRootPage(String passCode, String pageToken, List<JsonObject> acc, int page) {
        return requestShare(passCode, pageToken).compose(json -> {
            addFiles(json, acc);
            String next = json.getString("next_page_token");
            if (StringUtils.isNotBlank(next) && page + 1 < MAX_PAGES) {
                return listRootPage(passCode, next, acc, page + 1);
            }
            return Future.succeededFuture(acc);
        });
    }

    private Future<List<JsonObject>> listDetail(String parentId, String pageToken, List<JsonObject> acc, int page) {
        String url = API + "/share/detail?share_id=" + enc(shareId)
                + "&parent_id=" + enc(parentId)
                + "&pass_code_token=" + enc(passCodeToken)
                + "&limit=" + PAGE_SIZE
                + "&page_token=" + enc(pageToken)
                + "&thumbnail_size=SIZE_SMALL";
        return captchaToken("get:/drive/v1/share/detail")
                .compose(captcha -> apiGet(url, captcha).send())
                .compose(res -> {
                    JsonObject json = asJson(res);
                    String err = errorOf(json);
                    if (err != null) {
                        return Future.failedFuture(err);
                    }
                    addFiles(json, acc);
                    String next = json.getString("next_page_token");
                    if (StringUtils.isNotBlank(next) && page + 1 < MAX_PAGES) {
                        return listDetail(parentId, next, acc, page + 1);
                    }
                    return Future.succeededFuture(acc);
                });
    }

    private static void addFiles(JsonObject json, List<JsonObject> acc) {
        JsonArray files = json.getJsonArray("files", new JsonArray());
        for (int i = 0; i < files.size(); i++) {
            acc.add(files.getJsonObject(i));
        }
    }

    // ===================== 下载 =====================

    private Future<String> fileInfoLink(String fileId) {
        String url = API + "/share/file_info?share_id=" + enc(shareId)
                + "&file_id=" + enc(fileId)
                + "&pass_code_token=" + enc(passCodeToken)
                + "&space=";
        return captchaToken("get:/drive/v1/share/file_info")
                .compose(captcha -> apiGet(url, captcha).send())
                .compose(res -> {
                    JsonObject json = asJson(res);
                    String err = errorOf(json);
                    if (err != null) {
                        return Future.failedFuture(err);
                    }
                    JsonObject file = json.getJsonObject("file", json);
                    String link = extractDownloadUrl(file);
                    if (link == null) {
                        if (StringUtils.isBlank(accessToken)) {
                            return Future.failedFuture("迅雷云盘下载需要登录：请在配置文件 auths.xl.refresh_token"
                                    + "（或 auths.xl.token）中填写网页版登录凭证");
                        }
                        return Future.failedFuture("迅雷未返回下载地址（文件可能被限制下载或需要会员）");
                    }
                    return Future.succeededFuture(link);
                });
    }

    // ===================== 工具方法 =====================

    static String deviceIdFor(String seed) {
        try {
            return md5Hex("nfd-xl-" + (seed == null ? System.nanoTime() : seed));
        } catch (Exception e) {
            return "0123456789abcdef0123456789abcdef";
        }
    }

    static boolean isFolder(JsonObject f) {
        return FOLDER.equals(f.getString("kind"));
    }

    static JsonObject pickSingleFile(List<JsonObject> files) {
        if (files == null || files.size() != 1) {
            return null;
        }
        JsonObject only = files.get(0);
        return isFolder(only) ? null : only;
    }

    /** web_content_link 优先，其次 medias[].link.url */
    static String extractDownloadUrl(JsonObject file) {
        if (file == null) {
            return null;
        }
        String link = file.getString("web_content_link");
        if (StringUtils.isNotBlank(link)) {
            return link;
        }
        JsonArray medias = file.getJsonArray("medias");
        if (medias != null) {
            for (int i = 0; i < medias.size(); i++) {
                JsonObject media = medias.getJsonObject(i);
                JsonObject l = media == null ? null : media.getJsonObject("link");
                if (l != null && StringUtils.isNotBlank(l.getString("url"))) {
                    return l.getString("url");
                }
            }
        }
        return null;
    }

    /** API 错误：{"error":"captcha_invalid","error_code":9,"error_description":"..."} */
    static String errorOf(JsonObject json) {
        if (json == null) {
            return "迅雷云盘返回为空";
        }
        String error = json.getString("error");
        if (StringUtils.isBlank(error)) {
            return null;
        }
        Object code = json.getValue("error_code");
        String desc = json.getString("error_description", error);
        if ("unauthenticated".equals(error) || "invalid_account_or_password".equals(error)
                || Integer.valueOf(16).equals(code)) {
            desc = desc + "（登录凭证无效，请更新 auths.xl.refresh_token / token）";
        }
        return "迅雷云盘请求失败(" + error + (code != null ? "/" + code : "") + "): " + desc;
    }

    static String shareStatusMessage(String status, String text) {
        String reason = switch (status) {
            case "PASS_CODE_EMPTY" -> "需要提取码";
            case "PASS_CODE_ERROR" -> "提取码错误";
            case "DELETED", "NOT_FOUND" -> "分享已删除";
            case "EXPIRED" -> "分享已过期";
            case "SENSITIVE_RESOURCE", "SENSITIVE_WORD" -> "分享内容违规，已被屏蔽";
            case "AUDITING" -> "分享审核中";
            default -> StringUtils.defaultIfBlank(text, "分享不可用");
        };
        return "迅雷云盘分享不可用(" + status + "): " + reason;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private FileInfo toFileInfo(JsonObject f) {
        boolean folder = isFolder(f);
        long size = 0L;
        try {
            size = Long.parseLong(String.valueOf(f.getValue("size", "0")));
        } catch (NumberFormatException ignored) {
        }
        String id = f.getString("id");
        String name = f.getString("name");
        FileInfo info = new FileInfo()
                .setFileId(id)
                .setFileName(name)
                .setSize(folder ? 0L : size)
                .setSizeStr(folder ? "0B" : FileSizeConverter.convertToReadableSize(size))
                .setFileType(folder ? "folder" : "file")
                .setFileIcon(f.getString("icon_link"))
                .setHash(f.getString("hash"))
                .setCreateTime(DateTimeUtils.formatTimestampToDateTime(f.getString("created_time")))
                .setUpdateTime(DateTimeUtils.formatTimestampToDateTime(f.getString("modified_time")))
                .setPanType(shareLinkInfo.getType());
        if (folder) {
            String parserUrl = String.format("%s/v2/getFileList?url=%s&dirId=%s",
                    getDomainName(), enc(shareLinkInfo.getShareUrl()), enc(id));
            String pwd = shareLinkInfo.getSharePassword();
            if (StringUtils.isNotBlank(pwd) && !String.valueOf(shareLinkInfo.getShareUrl()).contains("pwd=")) {
                parserUrl += "&pwd=" + enc(pwd);
            }
            info.setParserUrl(appendAuthQuery(parserUrl));
        } else {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("share_id", shareId);
            ext.put("file_id", id);
            String pwd = shareLinkInfo.getSharePassword();
            if (StringUtils.isNotBlank(pwd) && !"-".equals(pwd)) {
                ext.put("pass_code", pwd);
            }
            ext.put("size", size);
            info.setExtParameters(ext);
            JsonObject paramJson = new JsonObject(ext).put("fileName", name);
            info.setParserUrl(appendAuthQuery(String.format("%s/v2/redirectUrl/%s/%s",
                    getDomainName(), shareLinkInfo.getType(), CommonUtils.urlBase64Encode(paramJson.encode()))));
        }
        return info;
    }
}
