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

        Button retry = new Button(this);
        retry.setText("重试");
        retry.setTextSize(12);
        Button openExternal = new Button(this);
        openExternal.setText("浏览器打开");
        openExternal.setTextSize(12);

        infoRow.addView(status, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        infoRow.addView(retry, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoRow.addView(openExternal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        s.setUserAgentString(s.getUserAgentString() + " DayFlowDDL/1");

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
                note("正在加载 " + shortUrl(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                currentUrl = url;
                note("已加载 " + shortUrl(url));
                Log.i(TAG, "page finished: " + url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request == null || !request.isForMainFrame()) {
                    return;
                }
                note("加载失败：" + (error == null ? "" : error.getDescription())
                        + "（" + shortUrl(request.getUrl() == null ? "" : request.getUrl().toString()) + "）");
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
                if (progress != null) {
                    progress.setProgress(newProgress);
                    progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
                }
            }

            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                if (m != null) {
                    Log.i(TAG, "console: " + m.message() + " @" + m.lineNumber());
                }
                return true;
            }
        });

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        root.addView(bar);
        root.addView(infoRow);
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
        s.setUserAgentString(s.getUserAgentString() + " DayFlowDDL/1");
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
        if (web != null) {
            try {
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }

    private void note(String text) {
        final String t = text;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (status != null) {
                    status.setText(t);
                }
            }
        });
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
