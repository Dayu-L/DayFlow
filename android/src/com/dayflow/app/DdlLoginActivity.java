package com.dayflow.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * 登录页：一个独立的 WebView，用来完成乐学 / 延河 / 智慧树的网页登录。
 *
 * 登录动作必须由用户在真实页面里完成（扫码、验证码、学校统一身份认证），
 * 所以这里不做任何自动化；点「完成」只是 flush Cookie 并关闭，
 * 真正的导出与导入在 DdlHub.onLoginResult 里做。
 *
 * 白屏排障：WebView 空白的常见原因有 证书链不被信任（onReceivedSslError）、
 * 渲染进程崩溃（onRenderProcessGone）、网络错误（onReceivedError）——
 * 这些默认都会安静地留一片白，所以这里都显式显示出来并留 logcat（tag: ktdld-login）。
 */
public class DdlLoginActivity extends Activity {

    private static final String TAG = "ktdld-login";

    private WebView web;
    private TextView status;
    private ProgressBar progress;
    private String source = "eclass";
    private String currentUrl = "";
    /** 最近的控制台错误（页面白屏时最有用的一条线索）。 */
    private final java.util.LinkedList<String> consoleErrors = new java.util.LinkedList<String>();
    /** 子资源（脚本/样式/字体/图片）加载失败记录：白屏最常见的原因是其中某一项。 */
    private final java.util.LinkedList<String> subErrors = new java.util.LinkedList<String>();
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable stopTimer;
    private int lastProgress = 0;
    private String lastStatus = "";
    /** 白屏时抓到的一小段 HTML（诊断用）。 */
    private String pageSnippet = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        source = getIntent() == null ? "eclass" : getIntent().getStringExtra("source");
        if (source == null || source.isEmpty()) {
            source = "eclass";
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        // ---- 顶栏：取消 / 标题 / 完成
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(8), dp(4));

        Button cancel = new Button(this);
        cancel.setText("取消");
        Button done = new Button(this);
        done.setText("完成");
        TextView title = new TextView(this);
        title.setText(DdlCookies.sourceName(source) + " 登录");
        title.setGravity(Gravity.CENTER);
        title.setTextSize(16);
        title.setTextColor(Color.BLACK);

        bar.addView(cancel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(done, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 状态行：正在加载 / 出错原因 + 重试、外部打开
        LinearLayout infoRow = new LinearLayout(this);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);
        infoRow.setPadding(dp(12), 0, dp(8), dp(4));

        status = new TextView(this);
        status.setTextSize(12);
        status.setTextColor(0xFF666666);
        status.setText("正在加载…");
        status.setPadding(dp(12), 0, dp(12), dp(4));

        Button retry = new Button(this);
        retry.setText("重试");
        retry.setTextSize(12);
        Button openExternal = new Button(this);
        openExternal.setText("浏览器打开");
        openExternal.setTextSize(12);
        Button probe = new Button(this);
        probe.setText("诊断");
        probe.setTextSize(12);
        Button netTest = new Button(this);
        netTest.setText("测联网");
        netTest.setTextSize(12);

        infoRow.addView(retry, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoRow.addView(openExternal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoRow.addView(probe, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoRow.addView(netTest, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // WebView 实现与版本：白屏时第一眼就能判断是不是旧内核 / 被 ROM 换过
        TextView engine = new TextView(this);
        engine.setTextSize(10);
        engine.setTextColor(0xFF999999);
        engine.setPadding(dp(12), 0, dp(12), dp(2));
        engine.setText("WebView 内核：" + webViewInfo());

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // 某些 ROM 的「安全浏览」会把校园域名判成可疑站点直接拦下，
        // 表现就是进度卡住、页面空白；登录页只填学校站点，关掉更稳。
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                s.setSafeBrowsingEnabled(false);
            }
        } catch (Throwable ignored) {
        }
        s.setBlockNetworkLoads(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) {
                    return false;
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme();
                if (scheme.equals("http") || scheme.equals("https")) {
                    return false; // 站内跳转交给 WebView 自己走（跨域 SSO 也一样）
                }
                // 非 http(s)（如 itms-services、alipays）交给系统
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                currentUrl = url;
                lastProgress = 0;
                note("正在加载 " + shortUrl(url));
                armStopTimer();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                disarmStopTimer();
                currentUrl = url;
                Log.i(TAG, "page finished: " + url);
                // SPA 白屏的典型形态：外壳加载成功、脚本挂了、body 里什么都没有。
                view.evaluateJavascript(
                        "(function(){try{var b=document.body;return b?(b.innerText||'').trim().length:-1;}catch(e){return -2;}})()",
                        new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                                String v = value == null ? "" : value.replace("\"", "").trim();
                                if ("0".equals(v)) {
                                    captureSnippet();
                                    note("页面已加载但内容为空（脚本执行失败，见下方错误）");
                                } else {
                                    note("已加载 " + shortUrl(currentUrl));
                                }
                            }
                        });
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request == null) {
                    return;
                }
                if (!request.isForMainFrame()) {
                    // 子资源失败：记下来（诊断里能看到是哪个 CDN 挂了）
                    String u = request.getUrl() == null ? "" : request.getUrl().toString();
                    String desc = error == null ? "" : String.valueOf(error.getDescription());
                    rememberSub(u + " → " + desc);
                    note("子资源失败：" + hostOf(u) + "（" + desc + "）");
                    return;
                }
                String desc = error == null ? "" : String.valueOf(error.getDescription());
                int code = error == null ? 0 : error.getErrorCode();
                note("加载失败：" + desc + "（code " + code + "，"
                        + shortUrl(request.getUrl() == null ? "" : request.getUrl().toString()) + "）"
                        + webviewHint(code));
                Log.w(TAG, "main frame error: " + (error == null ? "" : error.getErrorCode())
                        + " " + request.getUrl());
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            android.webkit.WebResourceResponse response) {
                if (request == null || !request.isForMainFrame() || response == null) {
                    return;
                }
                int code = response.getStatusCode();
                // 兼容老站点：只显示 4xx/5xx，静态资源 404 不打扰
                if (code >= 400) {
                    note("HTTP " + code + "：" + shortUrl(request.getUrl() == null ? "" : request.getUrl().toString()));
                    Log.w(TAG, "main frame http " + code + ": " + request.getUrl());
                }
            }

            /**
             * 证书链不被信任时 WebView 默认什么都不显示（一片白）。
             * 校园站点常缺中间证书或用了自签网关，这里明确告知并允许用户自己决定。
             */
            @Override
            public void onReceivedSslError(WebView view, final SslErrorHandler handler, SslError error) {
                String why = error == null ? "" : ("证书问题：" + error.getPrimaryError());
                note(why + "，可选择继续访问");
                Log.w(TAG, "ssl error: " + where(error));
                new AlertDialog.Builder(DdlLoginActivity.this)
                        .setTitle("网站安全证书有问题")
                        .setMessage("学校站点使用了本机不信任的证书（常见于缺中间证书或网关自签）。\n继续访问会降低安全性，只建议在校园站点上这样做。")
                        .setPositiveButton("继续访问", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                handler.proceed();
                            }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                handler.cancel();
                                note("已取消访问（证书不受信任）");
                            }
                        })
                        .setCancelable(false)
                        .show();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // 渲染进程崩了，页面就是白的；重建一个 WebView 比留着白屏好。
                boolean crashed = false;
                if (android.os.Build.VERSION.SDK_INT >= 26 && detail != null) {
                    crashed = detail.didCrash();
                }
                Log.e(TAG, "render process gone, crashed=" + crashed);
                note("页面渲染进程异常，正在重建…");
                recreateWebView();
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                lastProgress = newProgress;
                if (progress != null) {
                    progress.setProgress(newProgress);
                    progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
                }
            }

            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                if (m == null) {
                    return true;
                }
                Log.i(TAG, "console[" + m.messageLevel() + "]: " + m.message() + " @" + m.lineNumber());
                if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    rememberConsole(m.message() + " @" + shortUrl(m.sourceId()) + ":" + m.lineNumber());
                    note("脚本错误：" + trim(m.message(), 60));
                }
                return true;
            }
        });

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        root.addView(bar);
        root.addView(status);
        root.addView(infoRow);
        root.addView(engine);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        load();

        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    CookieManager.getInstance().flush();
                } catch (Throwable ignored) {
                }
                setResult(RESULT_OK);
                finish();
            }
        });
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setResult(RESULT_CANCELED);
                finish();
            }
        });
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                load();
            }
        });
        // 用同一个 WebView 打开一个谁都能访问的页面：能开说明是站点/证书问题，
        // 也开不了说明是 WebView 内核联网被限制（ROM 限制或内核损坏）。
        probe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                note("正在测试 WebView 联网…");
                web.loadUrl("https://www.baidu.com/");
            }
        });
        netTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                note("正在测试 WebView 联网…");
                web.loadUrl("https://www.baidu.com/");
            }
        });
        openExternal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl.isEmpty() ? DdlCookies.loginPage(source) : currentUrl)));
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void load() {
        String url = DdlCookies.loginPage(source);
        currentUrl = url;
        Log.i(TAG, "load: " + url);
        note("正在打开 " + shortUrl(url));
        if (web != null) {
            web.loadUrl(url);
        }
    }

    /** 渲染进程挂掉后不能复用旧 WebView，重建并恢复当前地址。 */
    private void recreateWebView() {
        final String url = currentUrl;
        LinearLayout root = (LinearLayout) (web == null ? null : web.getParent());
        if (root == null) {
            return;
        }
        int idx = root.indexOfChild(web);
        root.removeView(web);
        try {
            web.destroy();
        } catch (Throwable ignored) {
        }
        WebView fresh = new WebView(this);
        WebSettings s = fresh.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        web = fresh;
        root.addView(fresh, idx, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        load();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        setResult(RESULT_CANCELED);
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        disarmStopTimer();
        if (web != null) {
            try {
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }

    /**
     * 8 秒还没加载完就 stopLoading。
     * 校园页面常挂在第三方统计/CDN 上（智慧树会拉 126 的验证码脚本、阿里 G6、
     * three.js 背景），资源不回来时进度就永远停在 40% 左右、页面一片白；
     * 停下未完成的请求，已经拿到的 DOM/脚本通常就能正常渲染了。
     */
    private void armStopTimer() {
        disarmStopTimer();
        stopTimer = new Runnable() {
            @Override
            public void run() {
                if (lastProgress < 100 && web != null) {
                    Log.w(TAG, "still loading at " + lastProgress + "%, stopLoading");
                    note("已停止等待未完成的资源（页面可能已可用）；仍空白就点重试");
                    web.stopLoading();
                }
            }
        };
        ui.postDelayed(stopTimer, 8000);
    }

    private void disarmStopTimer() {
        if (stopTimer != null) {
            ui.removeCallbacks(stopTimer);
            stopTimer = null;
        }
    }

    private void note(String text) {
        final String t = text;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                lastStatus = t;
                if (status != null) {
                    status.setText(t);
                }
            }
        });
    }

    /** 页面空白时抓一小段 HTML：很多「白屏」其实是 WAF 挑战页或 302 空响应。 */
    private void captureSnippet() {
        if (web == null) {
            return;
        }
        web.evaluateJavascript(
                "(function(){try{var t=(document.title||'');var h=document.documentElement?document.documentElement.outerHTML:'';return JSON.stringify({title:t,html:(h||'').slice(0,400)});}catch(e){return '';}})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String v) {
                        if (v == null || v.isEmpty() || "null".equals(v)) {
                            return;
                        }
                        String raw = v;
                        if (raw.startsWith("\"") && raw.endsWith("\"")) {
                            raw = raw.substring(1, raw.length() - 1).replace("\\\"", "\"").replace("\n", " ");
                        }
                        pageSnippet = raw;
                        Log.w(TAG, "blank page snippet: " + raw);
                    }
                });
    }

    private void rememberSub(String line) {
        synchronized (subErrors) {
            if (subErrors.size() >= 8) {
                subErrors.removeFirst();
            }
            subErrors.addLast(line);
        }
    }

    private static String hostOf(String url) {
        try {
            String h = new java.net.URI(url).getHost();
            return h == null ? url : h;
        } catch (Exception e) {
            return url;
        }
    }

    private void rememberConsole(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        consoleErrors.addLast(line);
        while (consoleErrors.size() > 5) {
            consoleErrors.removeFirst();
        }
    }

    /** 一段可以直接粘给开发者看的现场信息。 */
    private String diagnose() {
        String nl = System.getProperty("line.separator");
        StringBuilder sb = new StringBuilder();
        sb.append("DDL 登录诊断").append(nl);
        sb.append("source=").append(source).append(nl);
        sb.append("url=").append(currentUrl).append(nl);
        sb.append("engine=").append(webViewInfo()).append(nl);
        sb.append("platform=Android ").append(android.os.Build.VERSION.RELEASE)
                .append(" / ").append(android.os.Build.MODEL).append(nl);
        sb.append("status=").append(lastStatus).append(nl);
        sb.append("progress=").append(lastProgress).append(nl);
        if (pageSnippet != null && !pageSnippet.isEmpty()) {
            sb.append("snippet=").append(pageSnippet).append(nl);
        }
        synchronized (subErrors) {
            int i = 1;
            for (String e : subErrors) {
                sb.append("sub").append(i++).append("=").append(e).append(nl);
            }
        }
        synchronized (consoleErrors) {
            int i = 1;
            for (String e : consoleErrors) {
                sb.append("console").append(i++).append("=").append(e).append(nl);
            }
        }
        return sb.toString();
    }

    private static String trim(String s, int n) {
        if (s == null) {
            return "";
        }
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** WebView 实现与版本（Android 26+ 才有 API）。 */
    private static String webViewInfo() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.content.pm.PackageInfo pi = WebView.getCurrentWebViewPackage();
                if (pi != null) {
                    return pi.packageName + " " + pi.versionName;
                }
            }
            return "未知（Android " + android.os.Build.VERSION.RELEASE + "）";
        } catch (Throwable t) {
            return "读取失败";
        }
    }

    /**
     * 把 WebView 的 net::ERR_* 翻成「大概率是什么问题」。
     * 国内 ROM 会限制 WebView 进程联网、或把 WebView 换成旧内核，
     * 这两种情况下系统浏览器正常、App 内全白，这个提示能省掉一轮猜测。
     */
    private static String webviewHint(int code) {
        switch (code) {
            case android.webkit.WebViewClient.ERROR_HOST_LOOKUP:
                return "；域名解析失败：WebView 内核可能被限制联网（小米/OPPO 等需在系统设置里允许 Android System WebView 联网）";
            case android.webkit.WebViewClient.ERROR_CONNECT:
            case android.webkit.WebViewClient.ERROR_TIMEOUT:
                return "；连接超时：校园网/VPN 未连上，或 WebView 被限流";
            case android.webkit.WebViewClient.ERROR_FAILED_SSL_HANDSHAKE:
                return "；TLS 握手失败：WebView 内核太旧，可在应用商店更新「Android System WebView」";
            case android.webkit.WebViewClient.ERROR_UNSUPPORTED_SCHEME:
            case android.webkit.WebViewClient.ERROR_BAD_URL:
                return "；地址不支持";
            case android.webkit.WebViewClient.ERROR_FILE_NOT_FOUND:
            case android.webkit.WebViewClient.ERROR_FILE:
                return "；资源不存在";
            default:
                return "";
        }
    }

    private static String shortUrl(String url) {
        if (url == null) {
            return "";
        }
        String s = url.replace("https://", "").replace("http://", "");
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    private static String where(SslError e) {
        if (e == null) {
            return "";
        }
        return "code=" + e.getPrimaryError() + " url=" + e.getUrl();
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
