package com.dayflow.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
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

    DdlHub(Activity act, WebView web) {
        this.act = act;
        this.web = web;
        this.core = new DdlCore(act, new File(act.getFilesDir(), "ddl").getAbsolutePath());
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

        JSONObject sessions = core.call("session.list", null, 10000);
        if (!hasAnyCookies(sessions)) {
            // 首次启动常常还没登录:只更新状态(设置页会显示「未登录」),
            // 不弹错误提示,免得每次开 App 都打扰。
            refreshStatus();
            return;
        }

        JSONObject status = core.call("status", null, 10000);
        if (!status.optBoolean("refreshing")) {
            JSONObject params = new JSONObject();
            params.put("deep", deep);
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

        String lastError = status.optString("last_error", "");
        JSONObject view = core.call("view.get", new JSONObject().put("urgent_days", 3), 15000);
        lastView = view.toString();
        if (!lastError.isEmpty()) {
            // 部分数据源失败时仍然把能拿到的数据给前端，同时提示原因。
            emitJs("window.__dayflowDdlError(" + JSONObject.quote(shortReason(lastError)) + ")");
        }
        emitJs("window.__dayflowDdl(" + JSONObject.quote(lastView) + ")");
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

    private String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
