package ru.greentest.samovyvoz;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.util.Base64;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/** Оболочка: показывает assets/index.html, даёт камеру, выбор файлов, «Поделиться», съёмку кнопкой громкости. */
public class MainActivity extends Activity {
    private static final String START = "https://appassets.androidplatform.net/assets/index.html";
    private static final int REQ_FILE = 1, REQ_CAM = 2;

    private WebView web;
    private ValueCallback<Uri[]> fileCb;
    private PermissionRequest pendingPerm;
    private volatile boolean camOpen = false;
    private File outFile;
    private OutputStream out;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setSupportZoom(false);
        s.setTextZoom(100);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(() -> {
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        req.grant(req.getResources());
                    } else {
                        pendingPerm = req;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                boolean img = false;
                String[] types = p.getAcceptTypes();
                if (types != null) for (String t : types) if (t != null && t.startsWith("image")) img = true;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(img ? "image/*" : "*/*");
                if (p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(i, "Выберите файл"), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        if (b == null) web.loadUrl(START); else web.restoreState(b);
    }

    @Override
    protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        web.saveState(b);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_CAM || pendingPerm == null) return;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pendingPerm.grant(pendingPerm.getResources());
        else {
            pendingPerm.deny();
            Toast.makeText(this, "Без разрешения камера не работает. Разрешите её в настройках приложения.", Toast.LENGTH_LONG).show();
        }
        pendingPerm = null;
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != REQ_FILE || fileCb == null) return;
        Uri[] uris = null;
        if (result == RESULT_OK && data != null) {
            ClipData cd = data.getClipData();
            if (cd != null && cd.getItemCount() > 0) {
                uris = new Uri[cd.getItemCount()];
                for (int i = 0; i < uris.length; i++) uris[i] = cd.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                uris = new Uri[]{data.getData()};
            }
        }
        fileCb.onReceiveValue(uris);
        fileCb = null;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (camOpen && (k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0)
                web.evaluateJavascript("window.__vol&&window.__vol()", null);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__back?window.__back():'exit'", v -> {
            if (v != null && v.contains("exit")) finish();
        });
    }

    private static String mimeOf(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (n.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    /** Мост для страницы: файл передаётся частями (begin → chunk… → end), затем shareAll / openLast / finishPrint. */
    private class Bridge {
        private final ArrayList<File> ready = new ArrayList<>();

        @JavascriptInterface
        public void setCam(boolean on) {
            camOpen = on;
        }

        /** Начать новую передачу: убрать прежние временные файлы. */
        @JavascriptInterface
        public synchronized void reset() {
            closeOut();
            ready.clear();
            File[] old = new File(getCacheDir(), "export").listFiles();
            if (old != null) for (File f : old) f.delete();
        }

        @JavascriptInterface
        public synchronized void begin(String name) {
            closeOut();
            try {
                File dir = new File(getCacheDir(), "export");
                dir.mkdirs();
                outFile = new File(dir, name.replaceAll("[\\\\/:*?\"<>|]", " "));
                out = new FileOutputStream(outFile);
            } catch (Exception e) {
                out = null;
                outFile = null;
            }
        }

        @JavascriptInterface
        public synchronized void chunk(String b64) {
            try {
                if (out != null) out.write(Base64.decode(b64, Base64.DEFAULT));
            } catch (Exception e) {
                closeOut();
                outFile = null;
            }
        }

        /** Файл передан целиком. */
        @JavascriptInterface
        public synchronized void end() {
            boolean ok = out != null && outFile != null;
            closeOut();
            if (ok) ready.add(outFile);
            outFile = null;
        }

        private void closeOut() {
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
            out = null;
        }

        private synchronized ArrayList<File> take() {
            ArrayList<File> list = new ArrayList<>(ready);
            ready.clear();
            return list;
        }

        /** Отправить переданные файлы через системное «Поделиться». */
        @JavascriptInterface
        public void shareAll() {
            final ArrayList<File> files = take();
            runOnUiThread(() -> {
                if (files.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Не удалось сохранить файл (мало места?)", Toast.LENGTH_LONG).show();
                    return;
                }
                ArrayList<Uri> uris = new ArrayList<>();
                String type = null;
                for (File f : files) {
                    uris.add(FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f));
                    String m = mimeOf(f.getName());
                    type = type == null || type.equals(m) ? m : "*/*";
                }
                Intent i;
                if (uris.size() == 1) {
                    i = new Intent(Intent.ACTION_SEND);
                    i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                    i.putExtra(Intent.EXTRA_SUBJECT, files.get(0).getName());
                } else {
                    i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                i.setType(type);
                ClipData clip = ClipData.newRawUri(files.get(0).getName(), uris.get(0));
                for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
                i.setClipData(clip);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "Отправить"));
            });
        }

        /** Отправить переданные файлы письмом: адрес, тема и текст уже заполнены, эксперту остаётся нажать «Отправить». */
        @JavascriptInterface
        public void mailAll(final String to, final String subject, final String body) {
            final ArrayList<File> files = take();
            runOnUiThread(() -> {
                if (files.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Не удалось сохранить файл (мало места?)", Toast.LENGTH_LONG).show();
                    return;
                }
                ArrayList<Uri> uris = new ArrayList<>();
                for (File f : files) uris.add(FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f));
                Intent i;
                if (uris.size() == 1) {
                    i = new Intent(Intent.ACTION_SEND);
                    i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                } else {
                    i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                i.setType("message/rfc822");
                i.putExtra(Intent.EXTRA_EMAIL, new String[]{to});
                i.putExtra(Intent.EXTRA_SUBJECT, subject);
                i.putExtra(Intent.EXTRA_TEXT, body);
                ClipData clip = ClipData.newRawUri(files.get(0).getName(), uris.get(0));
                for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
                i.setClipData(clip);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(i, "Отправить письмо"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "На телефоне нет почтового приложения", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Передать файлы сразу в приложение «Облако Mail.ru» (выбор папки — уже в нём). Нет приложения — обычное «Поделиться». */
        @JavascriptInterface
        public void cloudAll() {
            final ArrayList<File> files = take();
            runOnUiThread(() -> {
                if (files.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Не удалось сохранить файл (мало места?)", Toast.LENGTH_LONG).show();
                    return;
                }
                ArrayList<Uri> uris = new ArrayList<>();
                for (File f : files) uris.add(FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f));
                Intent i;
                if (uris.size() == 1) {
                    i = new Intent(Intent.ACTION_SEND);
                    i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                } else {
                    i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                i.setType("*/*");
                ClipData clip = ClipData.newRawUri(files.get(0).getName(), uris.get(0));
                for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
                i.setClipData(clip);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    i.setPackage("ru.mail.cloud");
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Приложение «Облако Mail.ru» не найдено — выберите его в списке или установите", Toast.LENGTH_LONG).show();
                    i.setPackage(null);
                    try { startActivity(Intent.createChooser(i, "Отправить")); } catch (Exception e2) { /* нечем отправить */ }
                }
            });
        }

        /** Открыть последний переданный файл в подходящем приложении (Word, Excel) — оттуда его печатают. */
        @JavascriptInterface
        public void openLast() {
            final ArrayList<File> files = take();
            runOnUiThread(() -> {
                if (files.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Не удалось сохранить файл (мало места?)", Toast.LENGTH_LONG).show();
                    return;
                }
                File f = files.get(files.size() - 1);
                Uri u = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(u, mimeOf(f.getName()));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(i, "Открыть"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "На телефоне нет приложения для файлов Word/Excel", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Для прежних версий страницы: один файл — сразу «Поделиться». */
        @JavascriptInterface
        public void finish() {
            end();
            shareAll();
        }

        /** PDF — на системную печать (принтер или «Сохранить как PDF»). */
        @JavascriptInterface
        public void finishPrint(final boolean landscape) {
            end();
            final ArrayList<File> files = take();
            runOnUiThread(() -> {
                if (files.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Не удалось подготовить документ к печати", Toast.LENGTH_LONG).show();
                    return;
                }
                File f = files.get(files.size() - 1);
                try {
                    PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                    PrintAttributes attrs = new PrintAttributes.Builder()
                            .setMediaSize(landscape ? PrintAttributes.MediaSize.ISO_A4.asLandscape() : PrintAttributes.MediaSize.ISO_A4.asPortrait())
                            .build();
                    pm.print(f.getName(), new PdfFileAdapter(f), attrs);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Печать недоступна на этом телефоне", Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    /** Отдаёт готовый PDF-файл системе печати без изменений. */
    private static class PdfFileAdapter extends PrintDocumentAdapter {
        private final File file;

        PdfFileAdapter(File file) {
            this.file = file;
        }

        @Override
        public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes, CancellationSignal cancellationSignal,
                             LayoutResultCallback callback, Bundle extras) {
            if (cancellationSignal.isCanceled()) {
                callback.onLayoutCancelled();
                return;
            }
            PrintDocumentInfo info = new PrintDocumentInfo.Builder(file.getName())
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                    .build();
            callback.onLayoutFinished(info, !newAttributes.equals(oldAttributes));
        }

        @Override
        public void onWrite(PageRange[] pages, ParcelFileDescriptor destination, CancellationSignal cancellationSignal,
                            WriteResultCallback callback) {
            try (InputStream in = new FileInputStream(file);
                 OutputStream os = new FileOutputStream(destination.getFileDescriptor())) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancellationSignal.isCanceled()) {
                        callback.onWriteCancelled();
                        return;
                    }
                    os.write(buf, 0, n);
                }
                callback.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
            } catch (Exception e) {
                callback.onWriteFailed(e.getMessage());
            }
        }
    }
}
