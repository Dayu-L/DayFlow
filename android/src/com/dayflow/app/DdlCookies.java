package com.dayflow.app;

import android.content.Context;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把 WebView 里的登录 Cookie 导成内核要的 JSON。
 *
 * CookieManager.getCookie(url) 只按 URL 返回 "k=v; k2=v2"，拿不到每个 Cookie
 * 真正的 Domain/Path。这里按「URL 的站点后缀」推断 domain（zy-eclass.bit.edu.cn
 * -> bit.edu.cn，xx.zhihuishu.com -> zhihuishu.com），path 统一 "/"：
 * 校园平台的会话 Cookie 基本都种在站点后缀上，这样同一后缀下的多个子域
 * （智慧树的 passport / onlineservice-api / ai-smart-course）都能收到。
 */
final class DdlCookies {

    /** 一个 Cookie；domain 不带前导点，与内核的 Cookie 结构一致。 */
    static final class C {
        final String name;
        final String value;
        final String domain;

        C(String name, String value, String domain) {
            this.name = name;
            this.value = value;
            this.domain = domain;
        }
    }

    private DdlCookies() {
    }

    /** 站点后缀（对 *.edu.cn / *.com.cn 这类二级后缀做特殊处理）。 */
    static String baseDomain(String host) {
        if (host == null) {
            return "";
        }
        host = host.toLowerCase();
        String[] p = host.split("\\.");
        if (p.length <= 2) {
            return host;
        }
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        if (last2.equals("edu.cn") || last2.equals("com.cn") || last2.equals("net.cn")
                || last2.equals("org.cn") || last2.equals("gov.cn") || last2.equals("co.uk")) {
            return p.length >= 3 ? p[p.length - 3] + "." + last2 : last2;
        }
        return last2;
    }

    static String hostOf(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /** 导出若干 URL 上可见的 Cookie，按 (domain,name) 去重。 */
    static Map<String, C> collect(String... urls) {
        CookieManager cm = CookieManager.getInstance();
        Map<String, C> out = new LinkedHashMap<String, C>();
        for (String url : urls) {
            String raw;
            try {
                raw = cm.getCookie(url);
            } catch (Exception e) {
                continue;
            }
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String domain = baseDomain(hostOf(url));
            for (String pair : raw.split(";")) {
                pair = pair.trim();
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (name.isEmpty()) {
                    continue;
                }
                out.put(name + "@" + domain, new C(name, value, domain));
            }
        }
        return out;
    }

    /** 转成内核 session.import 的 cookies 数组。 */
    static JSONArray toJson(Map<String, C> cookies) {
        JSONArray arr = new JSONArray();
        for (C c : cookies.values()) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", c.name);
                o.put("value", c.value);
                o.put("domain", c.domain);
                o.put("path", "/");
                arr.put(o);
            } catch (Exception ignored) {
                // JSONObject.put 不会真抛；留个兜底
            }
        }
        return arr;
    }

    /** 数据源中文名，用于按钮与提示。 */
    static String sourceName(String source) {
        if ("eclass".equals(source)) {
            return "乐学";
        }
        if ("aita".equals(source)) {
            return "延河课堂";
        }
        return "智慧树";
    }

    /** 登录页地址（各平台的入口，登录成功后 Cookie 会落到对应后缀）。 */
    static String[] loginUrls(String source) {
        if ("eclass".equals(source)) {
            return new String[]{
                    "https://zy-eclass.bit.edu.cn/",
                    "https://zy-eclass.bit.edu.cn/user/index",
                    "https://login.bit.edu.cn/",
            };
        }
        if ("aita".equals(source)) {
            return new String[]{
                    "https://aita.yanhekt.cn/education/?tenant_code=21#/home",
                    "https://aita.yanhekt.cn/",
            };
        }
        return new String[]{
                "https://www.zhihuishu.com/",
                "https://passport.zhihuishu.com/",
                "https://onlineweb.zhihuishu.com/",
                "https://onlineexamh5new.zhihuishu.com/",
        };
    }

    static String loginPage(String source) {
        if ("eclass".equals(source)) {
            // 直接进「我的课程」页：根路径是 SPA 壳，个别 WebView 上会白屏到登录跳转完成
            return "https://zy-eclass.bit.edu.cn/user/index#/";
        }
        if ("aita".equals(source)) {
            return "https://aita.yanhekt.cn/education/?tenant_code=21#/home";
        }
        return "https://passport.zhihuishu.com/login?service=https%3A%2F%2Fonlineweb.zhihuishu.com%2Flogin";
    }

    /** 让 WebView 把 Cookie 落盘：登录完必须 flush，否则 getCookie 可能拿不到。 */
    static void flush(Context ctx) {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
            // 旧版本没有 flush 也不影响
        }
    }
}
