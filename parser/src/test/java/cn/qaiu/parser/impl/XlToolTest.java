package cn.qaiu.parser.impl;

import cn.qaiu.entity.ShareLinkInfo;
import cn.qaiu.parser.ParserCreate;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 迅雷云盘：链接识别、签名与响应处理。不访问网络。
 * mvn -pl parser -DskipTests=false -Dtest=XlToolTest test
 */
public class XlToolTest {

    @Test
    public void matchesShareLink() {
        ShareLinkInfo info = ParserCreate.fromShareUrl("https://pan.xunlei.com/s/VOUe4z_Wx_RHDrAw9bABjdpBA1?pwd=yr8q#")
                .getShareLinkInfo();
        assertEquals("xl", info.getType());
        assertEquals("VOUe4z_Wx_RHDrAw9bABjdpBA1", info.getShareKey());
        assertEquals("yr8q", info.getSharePassword());
        assertEquals("https://pan.xunlei.com/s/VOUe4z_Wx_RHDrAw9bABjdpBA1?pwd=yr8q", info.getStandardUrl());

        ShareLinkInfo noPwd = ParserCreate.fromShareUrl("https://pan.xunlei.com/s/VOabc").getShareLinkInfo();
        assertEquals("xl", noPwd.getType());
        assertEquals("VOabc", noPwd.getShareKey());
    }

    @Test
    public void captchaSignMatchesWebClient() {
        // 与网页版签名函数对同一输入的计算结果一致
        assertEquals("1.0dde0256f77a283d4d15624f5d8328e5",
                XlTool.captchaSign("0123456789abcdef0123456789abcdef", "1700000000000"));
        assertEquals(32, XlTool.deviceIdFor("VOabc").length());
        assertEquals(XlTool.deviceIdFor("VOabc"), XlTool.deviceIdFor("VOabc"));
    }

    @Test
    public void downloadUrlExtraction() {
        assertEquals("https://dl/x", XlTool.extractDownloadUrl(new JsonObject().put("web_content_link", "https://dl/x")));
        JsonObject withMedia = new JsonObject().put("web_content_link", "")
                .put("medias", new JsonArray().add(new JsonObject().put("link", new JsonObject().put("url", "https://m/y"))));
        assertEquals("https://m/y", XlTool.extractDownloadUrl(withMedia));
        assertNull(XlTool.extractDownloadUrl(new JsonObject()));
    }

    @Test
    public void pickSingleFile() {
        JsonObject folder = new JsonObject().put("kind", "drive#folder");
        JsonObject file = new JsonObject().put("kind", "drive#file");
        assertNull(XlTool.pickSingleFile(List.of(folder)));
        assertSame(file, XlTool.pickSingleFile(List.of(file)));
        assertNull(XlTool.pickSingleFile(List.of(file, file)));
    }

    @Test
    public void errorsAndStatus() {
        assertNull(XlTool.errorOf(new JsonObject().put("share_status", "OK")));
        String err = XlTool.errorOf(new JsonObject().put("error", "captcha_invalid").put("error_code", 9)
                .put("error_description", "验证码无效"));
        assertTrue(err.contains("captcha_invalid") && err.contains("验证码无效"));
        assertTrue(XlTool.errorOf(new JsonObject().put("error", "unauthenticated").put("error_code", 16))
                .contains("auths.xl"));
        assertTrue(XlTool.shareStatusMessage("PASS_CODE_ERROR", null).contains("提取码错误"));
        assertTrue(XlTool.shareStatusMessage("XYZ", "自定义").contains("自定义"));
        assertEquals("abc", XlTool.stripBearer("Bearer abc"));
        assertEquals("abc", XlTool.stripBearer("abc"));
    }
}
