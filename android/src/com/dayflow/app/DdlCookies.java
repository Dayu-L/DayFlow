package com.dayflow.app;

/**
 * 各平台的登录入口。
 *
 * 曾经这里还有「从 WebView 导出 Cookie」的一整套（collect/toJson/flush），
 * 配合内置的 DdlLoginActivity 使用；真机上各家 ROM 的 WebView 表现差异太大
 * （WAF 拦截、第三方 CDN 卡死、渲染空白），已整体撤掉，登录一律交给系统浏览器。
 *
 * 代价是浏览器的 Cookie 拿不回来，所以「自动抓 DDL」只走内核的学号密码直连；
 * 这里的地址只用于「自己打开看一眼 / 手动操作」。
 */
final class DdlCookies {

    private DdlCookies() {
    }

    /** 数据源中文名。 */
    static String sourceName(String source) {
        if ("eclass".equals(source)) {
            return "乐学";
        }
        if ("aita".equals(source)) {
            return "延河课堂";
        }
        return "智慧树";
    }

    /** 在系统浏览器里打开的登录页地址。 */
    static String loginPage(String source) {
        if ("eclass".equals(source)) {
            // 「我的课程」页：根路径是 SPA 壳，直接进这里会立刻跳转统一身份认证
            return "https://zy-eclass.bit.edu.cn/user/index#/";
        }
        if ("aita".equals(source)) {
            return "https://aita.yanhekt.cn/education/?tenant_code=21#/home";
        }
        return "https://passport.zhihuishu.com/login?service=https%3A%2F%2Fonlineweb.zhihuishu.com%2Flogin";
    }
}
