package com.shurufa.ime;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.*;
import static com.shurufa.ime.V2Probe.ok;

/** 在临时目录模拟 HTTP 200、206 和中断，检查 UI 和通知栏共用的字节进度。 */
final class DownloadTests {
    static final class Reply extends HttpURLConnection {
        final byte[] data;
        final String range;
        boolean closed;
        Reply(int code, byte[] bytes, String header) throws Exception {
            super(new URL("https://example.invalid/test.apk"));
            responseCode = code;
            data = bytes;
            range = header;
        }
        public void connect() {}
        public void disconnect() { closed = true; }
        public boolean usingProxy() { return false; }
        public int getResponseCode() { return responseCode; }
        public String getHeaderField(String name) { return "Content-Range".equals(name) ? range : null; }
        public InputStream getInputStream() { return new ByteArrayInputStream(data); }
    }

    static void run() throws Exception {
        File part = new File("app.part"), apk = new File("app.apk");
        byte[] body = new byte[150000];
        new Random(31).nextBytes(body);
        AppUpdate.Info app = new AppUpdate.Info();
        app.size = body.length;
        app.sha256 = AppUpdate.sha256(body);
        List<Long> log = new ArrayList<>();
        AppUpdate.Progress monitor = (done,total) -> {
            ok(total==body.length && done>=0 && done<=total && (log.isEmpty() || done>=log.get(log.size()-1)),
                    "进度在清单大小范围内递增");
            log.add(done);
        };
        Reply first = new Reply(200, Arrays.copyOf(body,71000),null);
        try { AppUpdate.transfer(app,first,part,apk,monitor); ok(false,"截断的响应不能成功"); }
        catch (IOException expected) {
            ok(first.closed && part.length()==71000 && !apk.exists(), "保留中断位置");
            ok(log.get(0)==0 && log.get(log.size()-1)==71000, "中断前的进度");
        }
        log.clear();
        byte[] rest = Arrays.copyOfRange(body,71000,body.length);
        Reply busy = new Reply(503, new byte[0],null);
        try { AppUpdate.transfer(app,busy,part,apk,monitor); ok(false,"服务器忙时不能报成功"); }
        catch (IOException expected) {
            ok(busy.closed && log.isEmpty() && part.length()==71000, "服务器忙时保留断点");
        }
        Reply wrong = new Reply(206,rest,"bytes 71001-149999/150000");
        try { AppUpdate.transfer(app,wrong,part,apk,monitor); ok(false,"拒绝错误偏移"); }
        catch (IOException expected) {
            ok(wrong.closed && log.isEmpty() && part.length()==71000, "不更新错误偏移的进度");
        }
        Reply resume = new Reply(206,rest,"bytes 71000-149999/150000");
        AppUpdate.transfer(app,resume,part,apk,monitor);
        ok("bytes=71000-".equals(resume.getRequestProperty("Range")) && resume.closed, "按实际文件长度续传");
        ok(log.get(0)==71000 && log.get(log.size()-1)==body.length, "续传不归零");
        ok(!part.exists() && Arrays.equals(Files.readAllBytes(apk.toPath()),body), "完整文件");
        Files.delete(apk.toPath());
        Files.write(part.toPath(),Arrays.copyOf(body,10));
        log.clear();
        AppUpdate.transfer(app,new Reply(200,body,null),part,apk,monitor);
        ok(log.get(0)==0 && apk.length()==body.length, "服务器返回整包时重置进度");
        Files.delete(apk.toPath());
        log.clear();
        body[3]^=1;
        try { AppUpdate.transfer(app,new Reply(200,body,null),part,apk,monitor); ok(false,"拒绝错误摘要"); }
        catch (IOException expected) { ok(!part.exists() && !apk.exists(), "字节收齐后仍需校验摘要"); }
        log.clear();
        Reply oversized = new Reply(200, Arrays.copyOf(body, body.length+10),null);
        try { AppUpdate.transfer(app,oversized,part,apk,monitor); ok(false,"拒绝过长的响应"); }
        catch (IOException expected) {
            ok(oversized.closed && !apk.exists() && part.length()<body.length && log.get(log.size()-1)<body.length,
                    "超长响应不报告下载完成");
        }
    }
}
