package com.dayflow.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 「延河 DDL」本机内核：把 ktdld（Go 子进程）接到 DayFlow 的 WebView 上。
 *
 * 分工：
 *   · 内核负责登录之后的抓取（乐学 / 延河 / 智慧树），把结果归一成一份 view JSON；
 *   · 前端 app.js 里原本就有消费这份 JSON 的逻辑（addDdl / 标记已完成 / 关课提醒），
 *     所以这里只负责「拿到数据并塞给 window.__dayflowDdl」；
 *   · 登录由 DdlLoginActivity 里的 WebView 完成，完成后把 Cookie 交给内核。
 *
 * 线程模型：RPC 全部在单线程池里跑（内核按行 JSON-RPC，天然串行）；
 * JS 调用只读缓存（lastStatus/lastView），不会阻塞 WebView。
 */
final class DdlHub {

    static final int REQ_LOGIN = 2001;

    private final Activity act;
    private final WebView web;
    private final DdlCore core;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private volatile String lastView = "";
    private volatile String lastStatus = "";
    private volatile String loginSource = "eclass";
    private volatile boolean statusBusy = false;

    /** 学号密码(AndroidKeyStore 加密);设备不支持时为 null,登录仍可用但不保存。 */
    private final DdlCreds creds;
    private volatile String pendingLoginId = "";
    private String pendingSid = "";
    private String pendingPwd = "";

    DdlHub(Activity act, WebView web) {
        this.act = act;
        this.web = web;
        this.core = new DdlCore(act, new File(act.getFilesDir(), "ddl").getAbsolutePath());
        this.creds = DdlCreds.open(act);
        this.core.setExitListener((code, err) -> {
            emitError("内核退出（" + code + "）：" + firstLine(err));
        });
    }

    /** 本机 APK 是否带内核可执行文件（旧安装包里没有）。 */
    boolean available() {
        return new File(act.getApplicationInfo().nativeLibraryDir, "libktdld.so").isFile();
    }

    String statusJson() {
        refreshStatusAsync();
        if (lastStatus.isEmpty()) {
            try {
                return new JSONObject().put("available", available()).put("running", false).toString();
            } catch (Exception e) {
                return "{\"available\":false}";
            }
        }
        return lastStatus;
    }

    String viewJson() {
        return lastView;
    }

    /** 触发一次同步；deep=true 会顺带做整课深扫（补齐已完成/已过期/问卷）。 */
    void requestSync(final boolean deep) {
        if (!available()) {
            emitError("这台机器上没有内置内核");
            return;
        }
        worker.execute(() -> {
            try {
                doSync(deep);
            } catch (Exception e) {
                emitError(human(e));
                refreshStatus();
            }
        });
    }

    /** 打开某一路的登录页；关闭后走 onLoginResult。 */
    void login(String source) {
        if (!available()) {
            emitError("这台机器上没有内置内核");
            return;
        }
        loginSource = source == null || source.isEmpty() ? "eclass" : source;
        Intent i = new Intent(act, DdlLoginActivity.class);
        i.putExtra("source", loginSource);
        act.startActivityForResult(i, REQ_LOGIN);
    }

    void onLoginResult() {
        final String source = loginSource;
        worker.execute(() -> {
            try {
                importCookies(source);
                emitJs("window.__dayflowDdlLogin(" + JSONObject.quote(source) + ")");
                doSync(false);
            } catch (Exception e) {
                emitError(human(e));
            }
        });
    }

    /** 清除某一路会话（src 为空时清三路）。 */
    void clearSession(final String src) {
        worker.execute(() -> {
            try {
                core.start(dnsCsv());
                String[] list = src == null || src.isEmpty()
                        ? new String[]{"eclass", "aita", "zhs"}
                        : new String[]{src};
                for (String s : list) {
                    core.call("session.clear", new JSONObject().put("source", s), 8000);
                }
                lastView = "";
                lastStatus = "";
                forgetCreds();
                emitJs("window.__dayflowDdlError('已清除登录，请重新登录')");
                refreshStatus();
            } catch (Exception e) {
                emitError(human(e));
            }
        });
    }

    void close() {
        core.stop();
        worker.shutdownNow();
    }

    // ---------------------------------------------------------------- 内部

    private void doSync(boolean deep) throws Exception {
        core.start(dnsCsv());

        // 最多两轮：第一轮发现乐学会话失效时用保存的学号密码静默重登，再抓一次。
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean haveCookies = hasAnyCookies(core.call("session.list", null, 10000));
            if (!haveCookies) {
                if (attempt == 0 && autoRelogin()) {
                    continue;
                }
                // 首次启动常常还没登录：只更新状态（设置页会显示「未登录」），
                // 不弹错误提示，免得每次开 App 都打扰。
                refreshStatus();
                return;
            }

            JSONObject status = core.call("status", null, 10000);
            if (!status.optBoolean("refreshing")) {
                JSONObject params = new JSONObject();
                params.put("deep", attempt == 0 ? deep : true);
                core.call("refresh.start", params, 15000);
            }

            // 刷新是异步的，这里轮询到结束；深扫可能几十秒，上限给 4 分钟。
            long deadline = System.currentTimeMillis() + 240000L;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(1200L);
                status = core.call("status", null, 10000);
                cacheStatus(status);
                if (!status.optBoolean("refreshing")) {
                    break;
                }
            }

            if (attempt == 0 && eclassExpired(status) && autoRelogin()) {
                continue;
            }
            emitView(status);
            return;
        }
    }

    private void emitView(JSONObject status) throws Exception {
        String lastError = status.optString("last_error", "");
        JSONObject view = core.call("view.get", new JSONObject().put("urgent_days", 3), 15000);
        lastView = view.toString();
        if (!lastError.isEmpty()) {
            // 部分数据源失败时仍然把能拿到的数据给前端，同时提示原因。
            emitJs("window.__dayflowDdlError(" + JSONObject.quote(shortReason(lastError)) + ")");
        }
        emitJs("window.__dayflowDdl(" + JSONObject.quote(lastView) + ")");
    }

    private boolean eclassExpired(JSONObject status) {
        JSONObject sources = status.optJSONObject("sources");
        if (sources == null) {
            return false;
        }
        JSONObject ec = sources.optJSONObject("eclass");
        return ec != null && !ec.optBoolean("ok", true);
    }

    /**
     * 用保存的学号密码静默重登（后台续期）。
     * 需要图形/短信验证码时把待输入状态推给前端，返回 false（这一轮不重试）。
     */
    private boolean autoRelogin() {
        if (creds == null || !creds.has()) {
            return false;
        }
        String sid = creds.sid();
        String pwd = creds.password();
        if (sid.isEmpty() || pwd.isEmpty()) {
            return false;
        }
        try {
            JSONObject params = new JSONObject();
            params.put("source", "eclass");
            params.put("username", sid);
            params.put("password", pwd);
            JSONObject res = core.call("login.start", params, 95000);
            if (res.optBoolean("done")) {
                sLog("[登录] 已用保存的学号密码自动续期");
                return true;
            }
            pendingLoginId = res.optString("login_id", "");
            pendingSid = sid;
            pendingPwd = pwd;
            emitJs("window.__dayflowDdlLoginPending(" + JSONObject.quote(res.toString()) + ")");
        } catch (Exception e) {
            // 自动续期失败安静降级：状态页会显示未登录，不打扰用户。
            sLog("[登录] 自动续期失败：" + human(e));
        }
        return false;
    }

    /** 忽略 / 取消忽略一个任务；完成后重新取一次视图并推给前端。 */
    void setIgnored(final String key, final boolean ignored) {
        if (!available()) {
            emitError("这台机器上没有内置内核");
            return;
        }
        worker.execute(() -> {
            try {
                core.start(dnsCsv());
                JSONObject params = new JSONObject();
                params.put("key", key);
                params.put("ignored", ignored);
                core.call("ignore.set", params, 10000);
                emitView(core.call("status", null, 10000));
            } catch (Exception e) {
                emitError(human(e));
            }
        });
    }

    // ---------------------------------------------------------------- 账密登录

    /** 学号+密码登录（乐学/延河）；可能需要验证码，结果通过回调给前端。 */
    void loginPassword(final String source, final String sid, final String pwd) {
        if (!available()) {
            emitError("这台机器上没有内置内核");
            return;
        }
        final String useSource = source == null || source.isEmpty() ? "eclass" : source;
        final String useSid = sid == null ? "" : sid.trim();
        worker.execute(() -> {
            try {
                core.start(dnsCsv());
                // 密码框留空且学号没变:用已保存的密码（前端允许只点按钮续期）。
                String usePwd = pwd == null ? "" : pwd;
                if (usePwd.isEmpty() && creds != null && creds.has() && useSid.equals(creds.sid().trim())) {
                    usePwd = creds.password();
                }
                JSONObject params = new JSONObject();
                params.put("source", useSource);
                params.put("username", useSid);
                params.put("password", usePwd);
                JSONObject res = core.call("login.start", params, 95000);
                onLoginResult(res, useSid, usePwd);
            } catch (Exception e) {
                emitError(human(e));
            }
        });
    }

    /** 提交图形/短信验证码，继续一次未完成的登录。 */
    void submitLoginCode(final String loginId, final String code) {
        worker.execute(() -> {
            try {
                JSONObject params = new JSONObject();
                params.put("login_id", loginId);
                params.put("code", code);
                JSONObject res = core.call("login.finish", params, 120000);
                onLoginResult(res, pendingSid, pendingPwd);
            } catch (Exception e) {
                emitError(human(e));
            }
        });
    }

    private void onLoginResult(JSONObject res, String sid, String pwd) throws Exception {
        String source = res.optString("source", "eclass");
        if (!res.optBoolean("done")) {
            pendingLoginId = res.optString("login_id", "");
            pendingSid = sid;
            pendingPwd = pwd;
            emitJs("window.__dayflowDdlLoginPending(" + JSONObject.quote(res.toString()) + ")");
            return;
        }
        if (creds != null) {
            creds.save(sid, pwd);
        }
        pendingLoginId = "";
        pendingSid = "";
        pendingPwd = "";
        sLog("[登录] " + source + " 密码登录成功");
        JSONObject done = new JSONObject();
        done.put("source", source);
        emitJs("window.__dayflowDdlLoginDone(" + JSONObject.quote(done.toString()) + ")");
        doSync(false);
    }

    boolean hasCreds() {
        return creds != null && creds.has();
    }

    String savedSid() {
        return creds == null ? "" : creds.sid();
    }

    void forgetCreds() {
        if (creds != null) {
            creds.clear();
        }
    }

    private void importCookies(String source) throws Exception {
        core.start(dnsCsv());
        Map<String, DdlCookies.C> cookies = DdlCookies.collect(DdlCookies.loginUrls(source));
        if (cookies.isEmpty()) {
            throw new IllegalStateException(DdlCookies.sourceName(source) + " 没拿到 Cookie，可能登录没完成");
        }
        JSONObject params = new JSONObject();
        params.put("source", source);
        params.put("cookies", DdlCookies.toJson(cookies));
        core.call("session.import", params, 15000);
    }

    private boolean hasAnyCookies(JSONObject sessions) {
        JSONArray arr = sessions.optJSONArray("sessions");
        if (arr == null) {
            return false;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s != null && s.optInt("cookies", 0) > 0) {
                return true;
            }
        }
        return false;
    }

    private void refreshStatusAsync() {
        if (!available() || statusBusy) {
            return;
        }
        statusBusy = true;
        worker.execute(() -> {
            try {
                refreshStatus();
            } finally {
                statusBusy = false;
            }
        });
    }

    private void refreshStatus() {
        try {
            core.start(dnsCsv());
            JSONObject status = core.call("status", null, 10000);
            cacheStatus(status);
            emitJs("window.__dayflowDdlStatus(" + JSONObject.quote(lastStatus) + ")");
        } catch (Exception e) {
            // 状态是锦上添花，失败就不打扰用户
        }
    }

    private void cacheStatus(JSONObject status) {
        try {
            status.put("available", available());
            status.put("running", core.isRunning());
            lastStatus = status.toString();
        } catch (Exception ignored) {
            // put 不会失败
        }
    }

    /** 安卓上内核需要显式 DNS：从当前网络的 LinkProperties 取。 */
    private String dnsCsv() {
        try {
            ConnectivityManager cm = (ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return "";
            }
            Network n = cm.getActiveNetwork();
            if (n == null) {
                return "";
            }
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) {
                return "";
            }
            List<InetAddress> dns = lp.getDnsServers();
            StringBuilder sb = new StringBuilder();
            for (InetAddress a : dns) {
                if (a == null || a.isLoopbackAddress()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(a.getHostAddress());
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private void emitJs(String js) {
        web.post(() -> {
            try {
                web.evaluateJavascript(js, null);
            } catch (Throwable ignored) {
                // 页面已销毁
            }
        });
    }

    private void emitError(String msg) {
        emitJs("window.__dayflowDdlError(" + JSONObject.quote(msg == null ? "未知错误" : msg) + ")");
    }

    /** 把内核的错误码翻成一句人话。 */
    private String human(Exception e) {
        if (e instanceof DdlCore.RpcException) {
            DdlCore.RpcException r = (DdlCore.RpcException) e;
            switch (r.code) {
                case -32002:
                    return "登录已失效，请到设置里重新登录";
                case -32001:
                    return "上一次同步还没结束";
                case -32004:
                    return "智慧树共享课需要先打开一次作业考试页";
                case -32003:
                    return "这台设备没有 JS 桥，智慧课程已跳过";
                default:
                    return r.getMessage();
            }
        }
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private String shortReason(String err) {
        if (err == null) {
            return "";
        }
        if (err.contains("未登录") || err.contains("会话")) {
            return "部分数据源登录已失效，只更新了能拿到的部分";
        }
        return firstLine(err);
    }

    private void sLog(String msg) {
        Log.i("ktdld", msg);
    }

    private String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
