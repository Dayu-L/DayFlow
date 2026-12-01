package com.dayflow.app;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 内核进程（libktdld.so）的 stdio JSON-RPC 2.0 客户端。
 *
 * 为什么是子进程而不是 gomobile：内核是纯 Go、零 CGO 的，交叉编译出来的
 * 可执行文件直接放进 APK 的 lib/<abi>/ 目录，安装时会解压到 nativeLibraryDir
 * （系统目录，允许 exec）。这样内核与 APK 完全解耦，宿主崩了内核也不影响，
 * 内核换版本只要换 .so。gomobile 会引入 NDK/JNI，编译链复杂得多。
 *
 * 协议：一行一个 JSON 对象；请求带 id，响应带同一个 id。
 * 日志走 stderr，不污染 stdout。
 */
final class DdlCore {

    interface ExitListener {
        void onExit(int code, String lastStderr);
    }

    static final class RpcException extends Exception {
        final int code;

        RpcException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static final String TAG = "ktdld";
    private static final int STDERR_LINES = 30;

    private final Context ctx;
    private final String dataDir;

    private Process proc;
    private Writer stdin;
    private final Map<Integer, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<Integer, CompletableFuture<JSONObject>>();
    private final AtomicInteger seq = new AtomicInteger(100);
    private final LinkedList<String> stderrTail = new LinkedList<String>();
    private volatile ExitListener exitListener;

    DdlCore(Context ctx, String dataDir) {
        this.ctx = ctx.getApplicationContext();
        this.dataDir = dataDir;
    }

    void setExitListener(ExitListener l) {
        this.exitListener = l;
    }

    synchronized boolean isRunning() {
        return proc != null && proc.isAlive();
    }

    /** 启动内核；重复调用无副作用。dnsCsv 为空表示让内核自己找 DNS。 */
    synchronized void start(String dnsCsv) throws IOException {
        if (isRunning()) {
            return;
        }
        stopLocked();

        File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libktdld.so");
        if (!bin.isFile()) {
            throw new IOException("找不到内核可执行文件：" + bin + "（APK 的 ABI 与手机不匹配？）");
        }
        // 安装时解压出来的原生库本就带执行位，这里再兜一次，避免个别 ROM 丢权限。
        bin.setExecutable(true, false);

        ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), "--stdio", "--data-dir", dataDir);
        if (dnsCsv != null && dnsCsv.length() > 0) {
            pb.command().add("--dns");
            pb.command().add(dnsCsv);
        }
        pb.directory(ctx.getFilesDir());
        pb.redirectErrorStream(false);
        proc = pb.start();
        stdin = new OutputStreamWriter(proc.getOutputStream(), "UTF-8");

        pumpStdout(proc);
        pumpStderr(proc);
        watchExit(proc);
    }

    private void pumpStdout(final Process p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty()) {
                            continue;
                        }
                        dispatch(line);
                    }
                } catch (IOException e) {
                    Log.i(TAG, "内核 stdout 关闭：" + e.getMessage());
                }
            }
        }, "ktdld-stdout");
        t.setDaemon(true);
        t.start();
    }

    private void dispatch(String line) {
        JSONObject obj;
        try {
            obj = new JSONObject(line);
        } catch (Exception e) {
            Log.w(TAG, "内核输出了非 JSON：" + line);
            return;
        }
        if (!obj.has("id")) {
            return; // 通知（当前内核不发）
        }
        CompletableFuture<JSONObject> f = pending.remove(obj.optInt("id", -1));
        if (f != null) {
            f.complete(obj);
        }
    }

    private void pumpStderr(final Process p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        Log.i(TAG, line);
                        synchronized (stderrTail) {
                            stderrTail.addLast(line);
                            while (stderrTail.size() > STDERR_LINES) {
                                stderrTail.removeFirst();
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // 进程退出时会走到这里，属于正常路径
                }
            }
        }, "ktdld-stderr");
        t.setDaemon(true);
        t.start();
    }

    private void watchExit(final Process p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                int code = -1;
                try {
                    code = p.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                for (CompletableFuture<JSONObject> f : pending.values()) {
                    f.completeExceptionally(new IOException("内核已退出"));
                }
                pending.clear();
                ExitListener l = exitListener;
                if (l != null) {
                    l.onExit(code, lastStderr());
                }
            }
        }, "ktdld-wait");
        t.setDaemon(true);
        t.start();
    }

    private String lastStderr() {
        synchronized (stderrTail) {
            StringBuilder sb = new StringBuilder();
            for (String s : stderrTail) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(s);
            }
            return sb.toString();
        }
    }

    /** 同步 RPC 调用；失败抛 RpcException（带内核错误码）或 IOException/超时。 */
    JSONObject call(String method, JSONObject params, long timeoutMs) throws Exception {
        Process p;
        Writer w;
        synchronized (this) {
            p = proc;
            w = stdin;
        }
        if (p == null || !p.isAlive() || w == null) {
            throw new IOException("内核未运行");
        }
        int id = seq.incrementAndGet();
        CompletableFuture<JSONObject> f = new CompletableFuture<JSONObject>();
        pending.put(id, f);

        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.put("params", params == null ? new JSONObject() : params);

        synchronized (this) {
            w.write(req.toString());
            w.write("\n");
            w.flush();
        }

        try {
            JSONObject resp = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (resp.has("error")) {
                JSONObject err = resp.optJSONObject("error");
                if (err != null) {
                    throw new RpcException(err.optInt("code", -32000), err.optString("message", "未知错误"));
                }
                throw new RpcException(-32000, "内核返回了错误");
            }
            JSONObject result = resp.optJSONObject("result");
            return result == null ? new JSONObject() : result;
        } finally {
            pending.remove(id);
        }
    }

    synchronized void stop() {
        stopLocked();
    }

    private void stopLocked() {
        Process p = proc;
        proc = null;
        stdin = null;
        if (p != null) {
            p.destroy();
        }
    }
}
