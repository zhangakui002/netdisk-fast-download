package cn.qaiu.parser.impl;

import cn.qaiu.entity.FileInfo;
import cn.qaiu.entity.ShareLinkInfo;
import cn.qaiu.parser.PanBase;
import cn.qaiu.util.CommonUtils;
import cn.qaiu.util.DateTimeUtils;
import cn.qaiu.util.FileSizeConverter;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.core.buffer.Buffer;
import org.apache.commons.lang3.StringUtils;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <a href="https://pan.baidu.com/">百度网盘</a> 分享链接解析。
 * <p>
 * 支持的链接：
 * <ul>
 *     <li>https://pan.baidu.com/s/1xxxx?pwd=abcd</li>
 *     <li>https://pan.baidu.com/share/init?surl=xxxx&amp;pwd=abcd</li>
 *     <li>yun.baidu.com 同上</li>
 * </ul>
 * 流程：
 * <ol>
 *     <li>有提取码时 POST /share/verify 换取 randsk（写入 BDCLND Cookie）；</li>
 *     <li>GET /share/list 列出根目录或子目录（匿名可用）；</li>
 *     <li>下载：GET /share/tplconfig 取 sign/timestamp，POST /api/sharedownload 取 dlink（必须登录：BDUSS）；</li>
 *     <li>带 netdisk UA 和 Cookie 请求 dlink，拿 302 后的 PCS 直链，只把 UA 透出给下载器，不透出 Cookie。</li>
 * </ol>
 * 认证配置：{@code auths.bd.cookie}，至少包含 {@code BDUSS=...}（建议同时带 STOKEN）。
 * 也可只填 {@code auths.bd.bduss}。
 * </p>
 */
public class BdTool extends PanBase {

    static final String API = "https://pan.baidu.com";
    static final String APP_ID = "250528";
    /** 百度 PCS 直链要求的 UA，下载器必须带上 */
    static final String DOWNLOAD_UA = "netdisk;P2SP;3.0.20.88";
    static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 50;

    private static final Pattern BDUSS_PATTERN = Pattern.compile("(?:^|;\\s*)BDUSS=([^;]+)");

    /** 完整 shorturl（以 1 开头） */
    private String shorturl;
    /** randsk，提取码校验通过后的分享会话 */
    private String randsk;
    private String shareId;
    private String uk;

    public BdTool(ShareLinkInfo shareLinkInfo) {
        super(shareLinkInfo);
    }

    // ===================== 入口 =====================

    @Override
    public Future<String> parse() {
        initShare()
                .compose(v -> listDir(null))
                .compose(list -> {
                    JsonObject target = pickSingleFile(list);
                    if (target == null) {
                        return Future.failedFuture("该分享包含多个文件或文件夹，请使用文件列表接口（/v2/getFileList）选择文件下载");
                    }
                    shareLinkInfo.getOtherParam().put("fileInfo", toFileInfo(target));
                    return resolveDownload(target.getValue("fs_id").toString());
                })
                .onSuccess(this::completeDownload)
                .onFailure(t -> fail(t, "百度网盘解析失败"));
        return future();
    }

    @Override
    public Future<List<FileInfo>> parseFileList() {
        String dirId = (String) shareLinkInfo.getOtherParam().get("dirId");
        return initShare()
                .compose(v -> {
                    if (StringUtils.isBlank(dirId) || "/".equals(dirId)) {
                        return listDir(null);
                    }
                    // 子目录需要 shareid/uk：先列一次根目录拿到它们
                    return listDir(null).compose(root -> listDir(dirId));
                })
                .map(list -> {
                    List<FileInfo> result = new ArrayList<>();
                    for (JsonObject item : list) {
                        result.add(toFileInfo(item));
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
        String fsId = paramJson.getString("fs_id");
        shorturl = paramJson.getString("shorturl");
        shareId = paramJson.getString("shareid");
        uk = paramJson.getString("uk");
        randsk = paramJson.getString("randsk");
        if (StringUtils.isAnyBlank(fsId, shorturl, shareId, uk)) {
            return Future.failedFuture("缺少必要的参数: fs_id/shorturl/shareid/uk");
        }
        shareLinkInfo.getOtherParam().put("fileName", paramJson.getString("fileName", ""));
        return resolveDownload(fsId).map(link -> {
            putDownloadMeta(link);
            return link.getString("url");
        });
    }

    // ===================== 分享会话 =====================

    /**
     * 把 shareKey 规范为完整 shorturl（1 开头）。
     * share/init?surl=xxx 形式的链接 surl 不带前导 1。
     */
    static String normalizeShorturl(String shareKey, String shareUrl) {
        if (shareKey == null) {
            return null;
        }
        String key = URLDecoder.decode(shareKey, StandardCharsets.UTF_8).trim();
        if (shareUrl != null && shareUrl.contains("surl=") && !shareUrl.contains("/s/")) {
            return "1" + key;
        }
        return key;
    }

    /** verify 接口用的 surl 不带前导 1 */
    static String verifySurl(String shorturl) {
        return shorturl != null && shorturl.startsWith("1") ? shorturl.substring(1) : shorturl;
    }

    private Future<Void> initShare() {
        shorturl = normalizeShorturl(shareLinkInfo.getShareKey(), shareLinkInfo.getShareUrl());
        if (StringUtils.isBlank(shorturl)) {
            return Future.failedFuture("分享链接无效");
        }
        String pwd = StringUtils.trimToEmpty(shareLinkInfo.getSharePassword());
        if (pwd.isEmpty() || "-".equals(pwd)) {
            return Future.succeededFuture();
        }
        String url = API + "/share/verify?surl=" + verifySurl(shorturl)
                + "&t=" + System.currentTimeMillis()
                + "&channel=chunlei&web=1&app_id=" + APP_ID + "&clienttype=0";
        MultiMap form = MultiMap.caseInsensitiveMultiMap()
                .set("pwd", pwd)
                .set("vcode", "")
                .set("vcode_str", "");
        return webRequest(client.postAbs(url))
                .putHeader("Referer", API + "/share/init?surl=" + verifySurl(shorturl))
                .sendForm(form)
                .compose(res -> {
                    JsonObject json = asJson(res);
                    int errno = json.getInteger("errno", -1);
                    if (errno != 0) {
                        return Future.failedFuture(errnoMessage("提取码校验", errno, json));
                    }
                    randsk = json.getString("randsk");
                    return Future.<Void>succeededFuture();
                });
    }

    /**
     * 列目录。dir 为空时列根目录（同时取 shareid / uk）。
     */
    private Future<List<JsonObject>> listDir(String dir) {
        List<JsonObject> all = new ArrayList<>();
        return listPage(dir, 1, all);
    }

    private Future<List<JsonObject>> listPage(String dir, int page, List<JsonObject> acc) {
        StringBuilder url = new StringBuilder(API + "/share/list?web=5&app_id=" + APP_ID
                + "&channel=chunlei&clienttype=5&desc=1&showempty=0&order=time")
                .append("&page=").append(page)
                .append("&num=").append(PAGE_SIZE);
        if (dir == null) {
            url.append("&shorturl=").append(verifySurl(shorturl)).append("&root=1");
        } else {
            url.append("&shareid=").append(shareId).append("&uk=").append(uk)
                    .append("&dir=").append(URLEncoder.encode(dir, StandardCharsets.UTF_8));
        }
        return webRequest(client.getAbs(url.toString()))
                .putHeader("Referer", API + "/s/" + shorturl)
                .send()
                .compose(res -> {
                    JsonObject json = asJson(res);
                    int errno = json.getInteger("errno", -1);
                    if (errno != 0) {
                        return Future.failedFuture(errnoMessage("获取文件列表", errno, json));
                    }
                    captureShareIds(json);
                    JsonArray list = json.getJsonArray("list", new JsonArray());
                    for (int i = 0; i < list.size(); i++) {
                        acc.add(list.getJsonObject(i));
                    }
                    boolean more = list.size() >= PAGE_SIZE && page < MAX_PAGES;
                    if (more) {
                        return listPage(dir, page + 1, acc);
                    }
                    if (shareId == null || uk == null) {
                        return fetchShortUrlInfo().map(v -> acc);
                    }
                    return Future.succeededFuture(acc);
                });
    }

    private void captureShareIds(JsonObject json) {
        if (shareId == null) {
            Object v = json.getValue("share_id", json.getValue("shareid"));
            if (v != null && StringUtils.isNotBlank(v.toString()) && !"0".equals(v.toString())) {
                shareId = v.toString();
            }
        }
        if (uk == null) {
            Object v = json.getValue("uk", json.getValue("share_uk"));
            if (v != null && StringUtils.isNotBlank(v.toString()) && !"0".equals(v.toString())) {
                uk = v.toString();
            }
        }
    }

    /** /share/list 响应里没带 shareid/uk 时，用 shorturlinfo 补齐 */
    private Future<Void> fetchShortUrlInfo() {
        String url = API + "/api/shorturlinfo?web=5&app_id=" + APP_ID + "&clienttype=5&channel=chunlei"
                + "&shorturl=" + shorturl + "&root=1";
        return webRequest(client.getAbs(url))
                .putHeader("Referer", API + "/s/" + shorturl)
                .send()
                .compose(res -> {
                    captureShareIds(asJson(res));
                    if (shareId != null && uk != null) {
                        return Future.<Void>succeededFuture();
                    }
                    return fetchIdsFromSharePage();
                });
    }

    /** 最后兜底：从分享页 HTML 的 locals 中取 shareid / share_uk */
    private Future<Void> fetchIdsFromSharePage() {
        return webRequest(client.getAbs(API + "/s/" + shorturl))
                .send()
                .compose(res -> {
                    String html = res.bodyAsString();
                    captureIdsFromHtml(html);
                    if (shareId == null || uk == null) {
                        return Future.failedFuture("获取分享信息失败：未拿到 shareid/uk");
                    }
                    return Future.<Void>succeededFuture();
                });
    }

    private static final Pattern HTML_SHAREID = Pattern.compile("\"shareid\"\\s*:\\s*\"?(\\d+)");
    private static final Pattern HTML_UK = Pattern.compile("\"(?:share_uk|uk)\"\\s*:\\s*\"?(\\d+)");

    void captureIdsFromHtml(String html) {
        if (html == null) {
            return;
        }
        if (shareId == null) {
            Matcher m = HTML_SHAREID.matcher(html);
            if (m.find()) {
                shareId = m.group(1);
            }
        }
        if (uk == null) {
            Matcher m = HTML_UK.matcher(html);
            if (m.find() && !"0".equals(m.group(1))) {
                uk = m.group(1);
            }
        }
    }

    // ===================== 下载 =====================

    /**
     * 取下载直链。返回 {url, ua}。
     */
    private Future<JsonObject> resolveDownload(String fsId) {
        String bdCookie = loginCookie();
        if (bdCookie == null) {
            return Future.failedFuture("百度网盘下载必须登录：请在配置文件 auths.bd.cookie 中填写包含 BDUSS 的 Cookie，"
                    + "或在解析请求中携带 Cookie 类型的 auth");
        }
        String tplUrl = API + "/share/tplconfig?surl=" + shorturl
                + "&fields=sign,timestamp&channel=chunlei&web=1&app_id=" + APP_ID + "&clienttype=0";
        return webRequest(client.getAbs(tplUrl))
                .putHeader("Referer", API + "/s/" + shorturl)
                .send()
                .compose(res -> {
                    JsonObject json = asJson(res);
                    int errno = json.getInteger("errno", -1);
                    JsonObject data = json.getJsonObject("data");
                    if (errno != 0 || data == null) {
                        return Future.failedFuture(errnoMessage("获取下载签名", errno, json));
                    }
                    String sign = data.getString("sign");
                    String timestamp = String.valueOf(data.getValue("timestamp"));
                    return shareDownload(fsId, sign, timestamp);
                })
                .compose(this::followDlink);
    }

    private Future<String> shareDownload(String fsId, String sign, String timestamp) {
        String url = API + "/api/sharedownload?app_id=" + APP_ID + "&channel=chunlei&clienttype=12&web=1"
                + "&sign=" + URLEncoder.encode(sign, StandardCharsets.UTF_8)
                + "&timestamp=" + timestamp;
        MultiMap form = MultiMap.caseInsensitiveMultiMap()
                .set("encrypt", "0")
                .set("product", "share")
                .set("type", "nolimit")
                .set("uk", uk)
                .set("primaryid", shareId)
                .set("fid_list", "[" + fsId + "]");
        String extra = buildExtra(randsk);
        if (extra != null) {
            form.set("extra", extra);
        }
        return webRequest(client.postAbs(url))
                .putHeader("Referer", API + "/s/" + shorturl)
                .sendForm(form)
                .compose(res -> {
                    JsonObject json = asJson(res);
                    int errno = json.getInteger("errno", -1);
                    String dlink = extractDlink(json);
                    if (errno != 0 || dlink == null) {
                        return Future.failedFuture(errnoMessage("获取下载链接", errno, json));
                    }
                    return Future.succeededFuture(dlink);
                });
    }

    /**
     * dlink 需要 BDUSS 才能访问，访问后 302 到 PCS 直链。
     * 只把 302 后的直链交给用户，避免 Cookie 外泄。
     */
    private Future<JsonObject> followDlink(String dlink) {
        return clientNoRedirects.getAbs(dlink)
                .putHeader("User-Agent", DOWNLOAD_UA)
                .putHeader("Cookie", loginCookie())
                .send()
                .compose(res -> {
                    String location = res.getHeader("Location");
                    if (res.statusCode() >= 300 && res.statusCode() < 400 && StringUtils.isNotBlank(location)) {
                        return Future.succeededFuture(new JsonObject().put("url", location).put("ua", DOWNLOAD_UA));
                    }
                    if (res.statusCode() == 200) {
                        // 极少数情况下直接返回文件流：dlink 本身就是直链，但需要 Cookie，无法安全透出
                        return Future.failedFuture("百度未返回跳转直链(HTTP 200)，请稍后重试");
                    }
                    return Future.failedFuture("请求百度下载地址失败: HTTP " + res.statusCode()
                            + " " + StringUtils.abbreviate(res.bodyAsString(), 300));
                });
    }

    private void completeDownload(JsonObject link) {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", link.getString("ua", DOWNLOAD_UA));
        completeWithMeta(link.getString("url"), headers);
    }

    private void putDownloadMeta(JsonObject link) {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", link.getString("ua", DOWNLOAD_UA));
        shareLinkInfo.getOtherParam().put("downloadUrl", link.getString("url"));
        shareLinkInfo.getOtherParam().put("downloadHeaders", headers);
        shareLinkInfo.getOtherParam().put("needDownloader", true);
    }

    // ===================== 工具方法 =====================

    static String buildExtra(String randsk) {
        if (StringUtils.isBlank(randsk)) {
            return null;
        }
        String sekey = URLDecoder.decode(randsk, StandardCharsets.UTF_8);
        return new JsonObject().put("sekey", sekey).encode();
    }

    static String extractDlink(JsonObject json) {
        JsonArray list = json.getJsonArray("list");
        if (list == null || list.isEmpty()) {
            return null;
        }
        JsonObject first = list.getJsonObject(0);
        String dlink = first.getString("dlink");
        return StringUtils.isBlank(dlink) ? null : dlink;
    }

    /** 根目录只有一个文件时返回它，否则返回 null */
    static JsonObject pickSingleFile(List<JsonObject> list) {
        if (list == null || list.size() != 1) {
            return null;
        }
        JsonObject only = list.get(0);
        return isDir(only) ? null : only;
    }

    static long parseLong(Object v) {
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static boolean isDir(JsonObject item) {
        Object v = item.getValue("isdir");
        return v != null && ("1".equals(v.toString()) || Boolean.TRUE.equals(v));
    }

    /** 从配置的 Cookie 中提取 BDUSS；也接受单独的 bduss 字段 */
    static String normalizeLoginCookie(String cookie, String bduss) {
        if (StringUtils.isNotBlank(cookie)) {
            String c = cookie.trim();
            if (BDUSS_PATTERN.matcher(c).find()) {
                return c;
            }
            if (!c.contains("=")) {
                // 只粘贴了 BDUSS 的值
                return "BDUSS=" + c;
            }
        }
        if (StringUtils.isNotBlank(bduss)) {
            return "BDUSS=" + bduss.trim();
        }
        return null;
    }

    private String loginCookie() {
        Object authsObj = shareLinkInfo.getOtherParam().get("auths");
        if (!(authsObj instanceof MultiMap auths)) {
            return null;
        }
        return normalizeLoginCookie(auths.get("cookie"), auths.get("bduss"));
    }

    private String cookieHeader() {
        List<String> parts = new ArrayList<>();
        String login = loginCookie();
        if (login != null) {
            parts.add(login);
        }
        if (StringUtils.isNotBlank(randsk)) {
            parts.add("BDCLND=" + randsk);
        }
        return String.join("; ", parts);
    }

    private HttpRequest<Buffer> webRequest(HttpRequest<Buffer> req) {
        req.putHeader("User-Agent", WEB_UA)
                .putHeader("Accept", "application/json, text/plain, */*");
        String cookie = cookieHeader();
        if (!cookie.isEmpty()) {
            req.putHeader("Cookie", cookie);
        }
        return req;
    }

    static String errnoMessage(String action, int errno, JsonObject json) {
        String reason = switch (errno) {
            case -9 -> "提取码错误或分享已失效";
            case -12 -> "需要提取码";
            case -62 -> "请求过于频繁，百度要求输入验证码，请稍后再试";
            case -6 -> "登录失效，请更新 BDUSS Cookie";
            case -20 -> "百度要求验证码，请稍后再试或更换账号";
            case 2, 105 -> "分享链接无效或参数错误";
            case 112 -> "页面已过期，请重试";
            case 113 -> "签名错误，请重试";
            case 116 -> "分享不存在";
            case 117 -> "分享已过期";
            case 118 -> "没有下载权限（分享者禁止下载或文件违规）";
            case 121 -> "文件数量过多，请进入子目录选择文件";
            case -21 -> "分享已取消或不存在";
            case 9019 -> "需要提取码或提取码校验已失效";
            case 145 -> "分享链接已失效";
            default -> json.getString("show_msg", json.getString("errmsg", "未知错误"));
        };
        return "百度网盘" + action + "失败(errno=" + errno + "): " + reason;
    }

    private FileInfo toFileInfo(JsonObject item) {
        boolean dir = isDir(item);
        long size = parseLong(item.getValue("size"));
        String fsId = String.valueOf(item.getValue("fs_id"));
        String path = item.getString("path", "");
        String name = item.getString("server_filename", path.contains("/")
                ? path.substring(path.lastIndexOf('/') + 1) : path);
        FileInfo fileInfo = new FileInfo()
                .setFileId(fsId)
                .setFileName(name)
                .setFilePath(path)
                .setSize(dir ? 0L : size)
                .setSizeStr(dir ? "0B" : FileSizeConverter.convertToReadableSize(size))
                .setFileType(dir ? "folder" : "file")
                .setHash(item.getString("md5"))
                .setCreateTime(DateTimeUtils.formatTimestampToDateTime(String.valueOf(
                        item.getValue("server_ctime", item.getValue("local_ctime", "")))))
                .setUpdateTime(DateTimeUtils.formatTimestampToDateTime(String.valueOf(
                        item.getValue("server_mtime", item.getValue("local_mtime", "")))))
                .setPanType(shareLinkInfo.getType());
        if (dir) {
            String encodedUrl = URLEncoder.encode(shareLinkInfo.getShareUrl(), StandardCharsets.UTF_8);
            String parserUrl = String.format("%s/v2/getFileList?url=%s&dirId=%s",
                    getDomainName(), encodedUrl, URLEncoder.encode(path, StandardCharsets.UTF_8));
            String pwd = shareLinkInfo.getSharePassword();
            if (StringUtils.isNotBlank(pwd) && !shareLinkInfo.getShareUrl().contains("pwd=")) {
                parserUrl += "&pwd=" + URLEncoder.encode(pwd, StandardCharsets.UTF_8);
            }
            fileInfo.setParserUrl(appendAuthQuery(parserUrl));
        } else {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("fs_id", fsId);
            ext.put("shorturl", shorturl);
            ext.put("shareid", shareId);
            ext.put("uk", uk);
            if (StringUtils.isNotBlank(randsk)) {
                ext.put("randsk", randsk);
            }
            ext.put("size", size);
            ext.put("needDownloader", true);
            Map<String, String> dlHeaders = new HashMap<>();
            dlHeaders.put("User-Agent", DOWNLOAD_UA);
            ext.put("downloadHeaders", dlHeaders);
            fileInfo.setExtParameters(ext);
            JsonObject paramJson = new JsonObject(ext).put("fileName", name);
            paramJson.remove("downloadHeaders");
            String param = CommonUtils.urlBase64Encode(paramJson.encode());
            fileInfo.setParserUrl(appendAuthQuery(String.format("%s/v2/redirectUrl/%s/%s",
                    getDomainName(), shareLinkInfo.getType(), param)));
        }
        return fileInfo;
    }
}
