package cn.qaiu.parser.impl;

import cn.qaiu.entity.ShareLinkInfo;
import cn.qaiu.parser.ParserCreate;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 百度网盘：链接识别与响应处理。不访问网络。
 * mvn -pl parser -DskipTests=false -Dtest=BdToolTest test
 */
public class BdToolTest {

    @Test
    public void matchesShareLinkWithPwd() {
        ShareLinkInfo info = ParserCreate.fromShareUrl("https://pan.baidu.com/s/1hY_Ook1K2if1cjjwLAAPaw?pwd=7a2t")
                .getShareLinkInfo();
        assertEquals("bd", info.getType());
        assertEquals("1hY_Ook1K2if1cjjwLAAPaw", info.getShareKey());
        assertEquals("7a2t", info.getSharePassword());
        assertEquals("https://pan.baidu.com/s/1hY_Ook1K2if1cjjwLAAPaw?pwd=7a2t", info.getStandardUrl());
    }

    @Test
    public void matchesShareLinkWithoutPwd() {
        ShareLinkInfo info = ParserCreate.fromShareUrl("https://pan.baidu.com/s/1abcDEF-x_y").getShareLinkInfo();
        assertEquals("bd", info.getType());
        assertEquals("1abcDEF-x_y", info.getShareKey());
        assertTrue(info.getSharePassword() == null || info.getSharePassword().isEmpty());
    }

    @Test
    public void matchesInitLinkAndYunDomain() {
        ShareLinkInfo init = ParserCreate.fromShareUrl(
                "https://pan.baidu.com/share/init?surl=hY_Ook1K2if1cjjwLAAPaw&pwd=7a2t").getShareLinkInfo();
        assertEquals("bd", init.getType());
        assertEquals("7a2t", init.getSharePassword());
        assertEquals("1hY_Ook1K2if1cjjwLAAPaw", BdTool.normalizeShorturl(init.getShareKey(), init.getShareUrl()));

        ShareLinkInfo yun = ParserCreate.fromShareUrl("https://yun.baidu.com/s/1xyz?pwd=abcd").getShareLinkInfo();
        assertEquals("bd", yun.getType());
        assertEquals("abcd", yun.getSharePassword());
    }

    @Test
    public void pwdAfterOtherParams() {
        ShareLinkInfo info = ParserCreate.fromShareUrl("https://pan.baidu.com/s/1xyz?from=init&pwd=abcd#list")
                .getShareLinkInfo();
        assertEquals("abcd", info.getSharePassword());
    }

    @Test
    public void shorturlForms() {
        assertEquals("1abc", BdTool.normalizeShorturl("1abc", "https://pan.baidu.com/s/1abc"));
        assertEquals("abc", BdTool.verifySurl("1abc"));
    }

    @Test
    public void extraUsesDecodedRandsk() {
        assertNull(BdTool.buildExtra(null));
        assertEquals("{\"sekey\":\"c7/Wp+x=\"}", BdTool.buildExtra("c7%2FWp%2Bx%3D"));
    }

    @Test
    public void dlinkAndSingleFilePick() {
        JsonObject res = new JsonObject().put("errno", 0)
                .put("list", new JsonArray().add(new JsonObject().put("dlink", "https://d.pcs.baidu.com/file/x")));
        assertEquals("https://d.pcs.baidu.com/file/x", BdTool.extractDlink(res));
        assertNull(BdTool.extractDlink(new JsonObject().put("errno", -20)));

        // 实测：根目录返回字符串 isdir/size，子目录返回数字
        JsonObject dir = new JsonObject().put("isdir", "1").put("size", "0");
        JsonObject file = new JsonObject().put("isdir", 0).put("size", 2237838764L);
        assertTrue(BdTool.isDir(dir));
        assertFalse(BdTool.isDir(file));
        assertNull(BdTool.pickSingleFile(List.of(dir)));
        assertSame(file, BdTool.pickSingleFile(List.of(file)));
        assertNull(BdTool.pickSingleFile(List.of(file, file)));
        assertEquals(2237838764L, BdTool.parseLong(file.getValue("size")));
        assertEquals(0L, BdTool.parseLong("0"));
    }

    @Test
    public void loginCookieNormalization() {
        assertNull(BdTool.normalizeLoginCookie(null, null));
        assertEquals("BDUSS=abc; STOKEN=s", BdTool.normalizeLoginCookie("BDUSS=abc; STOKEN=s", null));
        assertEquals("BDUSS=abc", BdTool.normalizeLoginCookie("abc", null));
        assertEquals("BDUSS=xyz", BdTool.normalizeLoginCookie("STOKEN=s", "xyz"));
        assertNull(BdTool.normalizeLoginCookie("STOKEN=s", null));
    }

    @Test
    public void errnoMessages() {
        assertTrue(BdTool.errnoMessage("提取码校验", -9, new JsonObject()).contains("提取码错误"));
        assertTrue(BdTool.errnoMessage("获取文件列表", -21, new JsonObject()).contains("取消"));
        assertTrue(BdTool.errnoMessage("获取下载签名", 9019, new JsonObject()).contains("提取码"));
        assertTrue(BdTool.errnoMessage("x", 12345, new JsonObject().put("show_msg", "hello")).contains("hello"));
    }
}
