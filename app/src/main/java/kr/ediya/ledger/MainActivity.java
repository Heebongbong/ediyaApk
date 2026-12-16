package kr.ediya.ledger;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 웹 버전 화면(assets/www)을 WebView로 띄우고, 장부 폴더의 SQLite 장부를 JS 브리지(window.Android)로 연결한다.
 * 큰 데이터(장부 전체, 업로드 파일 내용)는 JS로 넘기지 않고 Java에서 처리한다.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_PICK_FILE = 1;
    private static final int REQUEST_SAVE_FILE = 2;
    private static final int REQUEST_PICK_FOLDER = 3;

    private WebView webView;
    private LedgerFolder ledger;
    private byte[] pendingSave;                      // 저장 위치를 고르는 동안 보관하는 내용
    private List<LedgerJson.Customer> pendingImport; // 업로드 확인창이 떠 있는 동안 보관하는 내용

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ledger = new LedgerFolder(this);

        webView = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE); // 표시줄 뒤 여백을 앱 헤더와 같은 흰색으로
        root.addView(webView);
        setContentView(root);
        applySystemBarPadding(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);

        // alert/confirm을 앱 대화상자로 띄운다 (기본 대화상자는 제목에 "'file://' 페이지 내용:"이 붙는다)
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("확인", (dialog, which) -> result.confirm())
                        .setOnCancelListener(dialog -> result.confirm())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("확인", (dialog, which) -> result.confirm())
                        .setNegativeButton("취소", (dialog, which) -> result.cancel())
                        .setOnCancelListener(dialog -> result.cancel())
                        .show();
                return true;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true; // 앱 밖 페이지로 이동 차단 (화면 전환은 #해시로만 한다)
            }
        });
        webView.addJavascriptInterface(new JsBridge(), "Android");
        webView.loadUrl("file:///android_asset/www/index.html");
    }

    /**
     * Android 15(API 35)부터는 앱 화면이 상단 표시줄·하단 내비게이션 바 뒤까지 그려진다(edge-to-edge 강제).
     * 그 영역과 키보드 높이만큼 여백을 줘서 웹 화면이 가려지지 않게 한다.
     * (WebView 자체의 padding은 내용 배치에 반영되지 않아 감싸는 레이아웃에 준다)
     */
    private void applySystemBarPadding(View root) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return;
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
    }

    // 화면에서 내려가면 DB를 닫고, 다시 오면 JS가 Android.resume()으로 다시 연다
    @Override
    protected void onPause() {
        super.onPause();
        ledger.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.evaluateJavascript("window.onAppResumed && window.onAppResumed()", null);
    }

    // 상세 → 목록처럼 #해시로 이동한 화면은 뒤로가기로 되돌린다
    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;

        if (requestCode == REQUEST_PICK_FILE && uri != null) {
            readPickedFile(uri);
        } else if (requestCode == REQUEST_SAVE_FILE) {
            if (uri != null) writeToUri(uri, pendingSave);
            pendingSave = null;
        } else if (requestCode == REQUEST_PICK_FOLDER && uri != null) {
            changeFolder(uri);
        }
    }

    // 업로드: 파일 검사·요약은 여기서 하고, JS에는 요약만 넘겨 확인창을 띄운다
    private void readPickedFile(Uri uri) {
        JSONObject summary = new JSONObject();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            List<LedgerJson.Customer> customers = LedgerJson.parse(new String(readAll(in), StandardCharsets.UTF_8));
            int logs = 0;
            for (LedgerJson.Customer c : customers) logs += c.logs.size();
            pendingImport = customers;
            summary.put("customers", customers.size()).put("logs", logs);
        } catch (IllegalArgumentException e) {
            putQuietly(summary, "error", e.getMessage());
        } catch (IOException | JSONException | NullPointerException e) {
            putQuietly(summary, "error", "파일을 읽지 못했습니다.");
        }
        callJs("onFilePicked", summary);
    }

    // 폴더 선택기는 SAF 문서 트리 주소를 주므로 실제 경로로 바꿔 쓴다 (모든 파일 접근 권한으로 직접 읽고 쓴다)
    private void changeFolder(Uri tree) {
        File folder = treeToFile(tree);
        JSONObject result;
        try {
            result = folder == null
                    ? new JSONObject().put("status", "error").put("message", "기기 저장공간의 폴더를 선택해주세요.")
                    : ledger.change(folder);
        } catch (JSONException e) {
            return;
        }
        callJs("onFolderChanged", result);
    }

    // "primary:Download/이디야장부" → /storage/emulated/0/Download/이디야장부, "1234-ABCD:장부" → /storage/1234-ABCD/장부
    private static File treeToFile(Uri tree) {
        if (!"com.android.externalstorage.documents".equals(tree.getAuthority())) return null;
        String[] parts = DocumentsContract.getTreeDocumentId(tree).split(":", 2);
        File volume = "primary".equals(parts[0])
                ? Environment.getExternalStorageDirectory()
                : new File("/storage/" + parts[0]);
        return parts.length < 2 || parts[1].isEmpty() ? volume : new File(volume, parts[1]);
    }

    private void writeToUri(Uri uri, byte[] content) {
        try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            out.write(content);
            toast("파일을 저장했습니다.");
        } catch (IOException | NullPointerException e) {
            toast("파일을 저장하지 못했습니다.");
        }
    }

    private void callJs(String function, JSONObject arg) {
        webView.evaluateJavascript("window." + function + "(" + arg + ")", null);
    }

    private static void putQuietly(JSONObject o, String key, String value) {
        try {
            o.put(key, value);
        } catch (JSONException ignored) {
            // 문자열 값은 실패하지 않는다
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
        return buffer.toByteArray();
    }

    /**
     * 웹 화면에서 window.Android.xxx()로 호출한다. 객체·목록은 JSON 문자열로 돌려준다.
     * 여기서 던진 예외는 JS 쪽에 Error로 전달된다.
     */
    private class JsBridge {

        // ── 시작 · 권한 · 폴더 ──

        @JavascriptInterface
        public String start() throws JSONException {
            return ledger.start().toString();
        }

        @JavascriptInterface
        public String resume() throws JSONException {
            return ledger.resume().toString();
        }

        /** 장부 폴더 파일과 앱 사본이 다를 때의 선택. useMirror: 사본으로 되돌리기 / false: 폴더 파일 사용 */
        @JavascriptInterface
        public String resolveConflict(boolean useMirror) throws JSONException {
            return ledger.resolveConflict(useMirror).toString();
        }

        @JavascriptInterface
        public void requestPermission() {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        }

        @JavascriptInterface
        public String useDefaultFolder() throws JSONException {
            return ledger.change(LedgerFolder.defaultFolder()).toString();
        }

        /** 폴더 선택기 → 결과는 window.onFolderChanged(result) */
        @JavascriptInterface
        public void chooseFolder() {
            runOnUiThread(() -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_PICK_FOLDER));
        }

        @JavascriptInterface
        public String folderPath() {
            return ledger.folderPath();
        }

        // ── 장부 ──

        @JavascriptInterface
        public String customers() throws Exception {
            return ledger.withDb(db -> db.customers().toString());
        }

        @JavascriptInterface
        public String logs(String customerId) throws Exception {
            return ledger.withDb(db -> db.logs(customerId).toString());
        }

        @JavascriptInterface
        public String addCustomer(String name, String phone, double amount, String date) throws Exception {
            return ledger.withDb(db -> db.addCustomer(name, phone, Math.round(amount), date).toString());
        }

        @JavascriptInterface
        public String updateCustomer(String id, String name, String phone) throws Exception {
            return ledger.withDb(db -> db.updateCustomer(id, name, phone).toString());
        }

        @JavascriptInterface
        public String setCustomerDeleted(String id, boolean deleted, String date) throws Exception {
            return ledger.withDb(db -> db.setCustomerDeleted(id, deleted, date).toString());
        }

        @JavascriptInterface
        public String addLog(String customerId, String type, String order, double amount, String date) throws Exception {
            return ledger.withDb(db -> db.addLog(customerId, type, order, Math.round(amount), date).toString());
        }

        @JavascriptInterface
        public String updateLog(String logId, String order, double amount) throws Exception {
            return ledger.withDb(db -> db.updateLog(logId, order, Math.round(amount)).toString());
        }

        @JavascriptInterface
        public String deleteLog(String logId) throws Exception {
            return ledger.withDb(db -> db.deleteLog(logId).toString());
        }

        // ── 백업 · 업로드 · 내보내기 ──

        /** name: 확인창에 보여준 파일명 (data_YYYY-MM-DD_HHmm.json) */
        @JavascriptInterface
        public String createBackup(String name) throws Exception {
            return ledger.createBackup(name);
        }

        @JavascriptInterface
        public String backups() throws JSONException {
            return ledger.backups().toString();
        }

        /** 백업 파일을 시스템 저장 화면으로 내보낸다. format: json | csv */
        @JavascriptInterface
        public void exportBackup(String name, String format) throws IOException {
            byte[] content = ledger.readBackup(name);
            boolean csv = "csv".equals(format);
            if (csv) content = LedgerJson.toCsv(new String(content, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            byte[] toSave = content;
            String fileName = csv ? name.replaceAll("\\.json$", ".csv") : name;
            runOnUiThread(() -> {
                pendingSave = toSave;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(csv ? "text/csv" : "application/json")
                        .putExtra(Intent.EXTRA_TITLE, fileName);
                startActivityForResult(intent, REQUEST_SAVE_FILE);
            });
        }

        /** 파일 선택기 → 검사 결과 요약은 window.onFilePicked({customers, logs} | {error}) */
        @JavascriptInterface
        public void pickFile() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*"); // 기기마다 .json의 MIME 인식이 달라 전체 허용 후 내용으로 검사
                startActivityForResult(intent, REQUEST_PICK_FILE);
            });
        }

        /** 확인창에서 승인한 업로드 실행: 현재 장부가 있으면 먼저 백업하고 교체. {backup: 파일명|null} */
        @JavascriptInterface
        public String importPicked() throws Exception {
            List<LedgerJson.Customer> customers = pendingImport;
            if (customers == null) throw new IllegalStateException("업로드할 파일이 없습니다.");
            boolean hasCurrent = ledger.withDb(db -> db.customerCount() > 0);
            String backup = hasCurrent ? ledger.createBackup() : null;
            ledger.withDb(db -> {
                db.replaceAll(customers);
                return null;
            });
            pendingImport = null;
            return new JSONObject().put("backup", backup == null ? JSONObject.NULL : backup).toString();
        }
    }
}
