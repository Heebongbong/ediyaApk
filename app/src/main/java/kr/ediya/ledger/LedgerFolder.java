package kr.ediya.ledger;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.media.MediaScannerConnection;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 장부 폴더(ledger.db + backups/)와 앱 내부 사본(mirror.db)을 관리한다.
 * 시작 흐름(폴더·파일 생성, 사본으로 복구)과 DB 열고 닫기가 여기 모여 있다 — README "앱 시작 흐름" 참고.
 *
 * 화면(JS 브리지 스레드)과 생명주기(UI 스레드)에서 함께 불리므로 공개 메서드는 모두 synchronized.
 */
final class LedgerFolder {

    interface DbCall<T> {
        T run(LedgerDb db) throws Exception;
    }

    static final String DB_NAME = "ledger.db";
    private static final String BACKUP_DIR = "backups";
    private static final String MIRROR_NAME = "mirror.db";
    private static final Pattern BACKUP_NAME = Pattern.compile("^data_\\d{4}-\\d{2}-\\d{2}(_\\d{4})?(_mirror)?\\.json$");

    private static final String PREFS = "ledger-folder";
    private static final String KEY_FOLDER = "folder";
    private static final String KEY_MIRROR_OF = "mirrorOf"; // 사본이 어느 폴더의 장부인지

    private final Context context;
    private final SharedPreferences prefs;
    private final File mirrorFile;

    private File folder;      // 열려 있는 장부 폴더 (시작 전 null)
    private LedgerDb db;      // 화면에서 내려가면 닫는다 (null)
    private long knownModified, knownLength; // 마지막으로 열거나 저장한 뒤의 ledger.db 상태
    private File pendingConflict;             // 사본 비교 선택 팝업을 기다리는 폴더

    LedgerFolder(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.mirrorFile = context.getDatabasePath(MIRROR_NAME);
    }

    static File defaultFolder() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "이디야장부");
    }

    static boolean hasPermission() {
        return Environment.isExternalStorageManager();
    }

    // ── 시작 · 폴더 지정 ───────────────────────────────────────

    /** 앱 시작: 저장된 폴더로 장부를 연다. {status: ready|needsPermission|needsFolder|conflict|error, folder, notice|message} */
    synchronized JSONObject start() throws JSONException {
        closeDb(); // 다시 불려도 열린 DB 위에 사본을 덮어쓰지 않도록
        if (!hasPermission()) return status("needsPermission");
        String saved = prefs.getString(KEY_FOLDER, null);
        if (saved == null) return status("needsFolder");
        return open(new File(saved), false);
    }

    /** 사용자가 고른 폴더로 바꾼다. 폴더에 ledger.db가 있으면 그 장부, 없으면 빈 장부로 시작 */
    synchronized JSONObject change(File newFolder) throws JSONException {
        closeDb();
        return open(newFolder, true);
    }

    /** 화면에 다시 올 때: 닫아 둔 DB를 다시 열고, 그 사이 밖에서 ledger.db가 바뀌었는지 알려준다 ({changed}) */
    synchronized JSONObject resume() throws JSONException {
        if (folder == null || !hasPermission()) return start().put("changed", true);
        if (db != null) return status("ready").put("changed", false);

        File dbFile = new File(folder, DB_NAME);
        boolean changed = !dbFile.exists() || dbFile.lastModified() != knownModified || dbFile.length() != knownLength;
        // 밖에서 지워지거나 바뀌었으면 시작 흐름(복구·사본 비교)을 그대로 거친다
        if (changed) return open(folder, false).put("changed", true);
        try {
            db = new LedgerDb(LedgerDb.open(dbFile), openMirror());
            rememberState();
        } catch (SQLiteException e) {
            return open(folder, false).put("changed", true);
        }
        return status("ready").put("changed", false);
    }

    /**
     * 사본 비교에서 선택 팝업이 떴을 때 사용자의 선택으로 시작한다. 어느 쪽을 골라도 다른 쪽 데이터는 파일로 남긴다.
     * useMirror: true = 앱 사본으로 되돌리기 (폴더 파일은 ledger.db.replaced-날짜시분 으로 보관)
     *            false = 폴더 파일 사용 (이전 사본은 backups/data_날짜_시분_mirror.json 으로 보관)
     */
    synchronized JSONObject resolveConflict(boolean useMirror) throws JSONException {
        File target = pendingConflict;
        if (target == null) return start();
        pendingConflict = null;
        File dbFile = new File(target, DB_NAME);
        String notice;
        try {
            if (useMirror) {
                File replaced = new File(target, DB_NAME + ".replaced-" + stamp());
                Files.move(dbFile.toPath(), replaced.toPath());
                copy(mirrorFile, dbFile);
                notice = "앱 사본으로 되돌렸습니다.\n기존 폴더 파일은 " + replaced.getName() + " 으로 보관했습니다.";
            } else {
                String saved = backupMirror(target);
                refreshMirror(dbFile);
                notice = "폴더 파일로 시작합니다.\n이전 앱 사본은 backups/" + saved + " 으로 보관했습니다.";
            }
            useFolder(target);
        } catch (IOException | SQLiteException | JSONException e) {
            return status("error").put("message", "장부를 열지 못했습니다.\n" + e.getMessage());
        }
        return status("ready").put("notice", notice).put("changed", true);
    }

    private JSONObject open(File target, boolean newChoice) throws JSONException {
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(target))) {
            // SD카드 제거 등: 엉뚱한 곳에 새로 만들지 않는다
            return status("error").put("message", "장부 폴더가 있는 저장소를 찾을 수 없습니다.\n" + target.getPath());
        }
        List<String> notices = new ArrayList<>();
        if (!target.exists()) {
            if (!target.mkdirs()) return status("error").put("message", "장부 폴더를 만들 수 없습니다.\n" + target.getPath());
            if (!newChoice) notices.add("장부 폴더가 없어 다시 만들었습니다.");
        }
        new File(target, BACKUP_DIR).mkdirs();

        File dbFile = new File(target, DB_NAME);
        // 사본은 "이 폴더의 장부"를 계속 따라온 경우에만 비교·복구에 쓴다 (새로 고른 폴더는 그 폴더 장부가 기준)
        boolean mirrorUsable = !newChoice && mirrorFile.exists() && target.getPath().equals(prefs.getString(KEY_MIRROR_OF, null));
        try {
            if (!dbFile.exists()) {
                if (mirrorUsable) {
                    copy(mirrorFile, dbFile);
                    notices.add("장부 파일(ledger.db)이 없어 마지막 저장본으로 복구했습니다.");
                } else {
                    createEmpty(dbFile);
                    if (newChoice) notices.add("이 폴더에 장부가 없어 빈 장부를 만들었습니다.");
                }
            } else if (newChoice) {
                notices.add("이 폴더의 장부를 열었습니다.");
            }

            SQLiteDatabase main = openChecked(dbFile);
            if (main == null) {
                if (!mirrorUsable) {
                    return status("error").put("message",
                            "장부 파일(ledger.db)이 손상되어 열 수 없습니다.\n다른 폴더를 선택하거나, 백업 파일이 있는 다른 폴더에서 시작한 뒤 업로드해 주세요.");
                }
                File broken = new File(target, DB_NAME + ".broken-" + stamp());
                Files.move(dbFile.toPath(), broken.toPath());
                copy(mirrorFile, dbFile);
                main = LedgerDb.open(dbFile);
                notices.add("장부 파일이 손상되어 " + broken.getName() + " 으로 보존하고, 마지막 저장본으로 복구했습니다.");
            }
            LedgerDb.ensureMeta(main); // 이 기능 이전에 만든 장부면 장부 ID·변경 번호를 붙인다

            Sync sync = mirrorUsable ? compareWithMirror(main) : Sync.REFRESH;
            if (sync == Sync.OLDER || sync == Sync.DIFFERENT) {
                JSONObject conflict = status("conflict")
                        .put("folder", target.getPath())
                        .put("reason", sync == Sync.OLDER ? "older" : "different")
                        .put("folderLedger", LedgerDb.summary(main));
                main.close();
                SQLiteDatabase mirror = LedgerDb.open(mirrorFile);
                conflict.put("mirrorLedger", LedgerDb.summary(mirror));
                mirror.close();
                pendingConflict = target;
                return conflict;
            }
            main.close(); // 사본을 맞추는 동안 닫아 둔다 (열린 상태로 복사하지 않기 위해)
            if (sync == Sync.REFRESH) refreshMirror(dbFile);
            useFolder(target);
        } catch (IOException | SQLiteException e) {
            return status("error").put("message", "장부를 열지 못했습니다.\n" + e.getMessage());
        }

        JSONObject result = status("ready");
        if (!notices.isEmpty()) result.put("notice", String.join("\n", notices));
        return result;
    }

    /** 장부 폴더 ledger.db와 앱 사본이 같은 장부의 같은 시점인지 비교한 결과 */
    private enum Sync {
        SAME,      // 같은 장부·같은 변경 번호 → 그대로 사용 (복사 없음)
        REFRESH,   // 사본이 없거나·예전 형식이거나·폴더 쪽이 더 최신 → 사본을 폴더 기준으로 갱신 (팝업 없음)
        OLDER,     // 폴더 쪽 변경 번호가 더 작음 → 폴더 파일이 예전 상태로 되돌려짐 → 선택 팝업
        DIFFERENT  // 장부 ID가 다름 → 폴더에 다른 장부 파일이 들어옴 → 선택 팝업
    }

    private Sync compareWithMirror(SQLiteDatabase main) {
        SQLiteDatabase mirror = openChecked(mirrorFile);
        if (mirror == null) return Sync.REFRESH;
        try {
            String mirrorId = LedgerDb.ledgerId(mirror);
            if (mirrorId == null) return Sync.REFRESH;
            if (!mirrorId.equals(LedgerDb.ledgerId(main))) return Sync.DIFFERENT;
            long mainRevision = LedgerDb.revision(main);
            long mirrorRevision = LedgerDb.revision(mirror);
            if (mainRevision == mirrorRevision) return Sync.SAME;
            return mainRevision > mirrorRevision ? Sync.REFRESH : Sync.OLDER;
        } finally {
            mirror.close();
        }
    }

    // 폴더를 현재 장부 폴더로 확정하고 장부·사본을 연다
    private void useFolder(File target) {
        prefs.edit().putString(KEY_FOLDER, target.getPath()).putString(KEY_MIRROR_OF, target.getPath()).apply();
        folder = target;
        db = new LedgerDb(LedgerDb.open(new File(target, DB_NAME)), openMirror());
        rememberState();
    }

    // 덮이기 전의 사본을 백업 JSON으로 남긴다
    private String backupMirror(File target) throws IOException, JSONException {
        SQLiteDatabase mirror = LedgerDb.open(mirrorFile);
        String json;
        try {
            json = LedgerJson.fromDb(new LedgerDb(mirror, null));
        } finally {
            mirror.close();
        }
        String name = "data_" + stamp() + "_mirror.json";
        writeBackup(target, name, json);
        return name;
    }

    // 열리지 않거나 검사에서 손상이 나오면 null
    private static SQLiteDatabase openChecked(File dbFile) {
        try {
            SQLiteDatabase main = LedgerDb.open(dbFile);
            if (LedgerDb.isHealthy(main)) return main;
            main.close();
        } catch (SQLiteException ignored) {
            // 손상
        }
        return null;
    }

    private void createEmpty(File dbFile) throws IOException {
        String init;
        try (InputStream in = context.getAssets().open("data_init.json")) {
            init = new String(MainActivity.readAll(in), StandardCharsets.UTF_8);
        }
        SQLiteDatabase main = LedgerDb.open(dbFile);
        try {
            new LedgerDb(main, null).replaceAll(LedgerJson.parse(init));
        } finally {
            main.close();
        }
    }

    private void refreshMirror(File dbFile) throws IOException {
        mirrorFile.getParentFile().mkdirs();
        copy(dbFile, mirrorFile);
    }

    private SQLiteDatabase openMirror() {
        try {
            return LedgerDb.open(mirrorFile);
        } catch (SQLiteException e) {
            return null; // 사본 없이도 장부는 쓸 수 있다
        }
    }

    // ── 화면 생명주기 ──────────────────────────────────────────

    /** 화면에서 내려갈 때: DB를 닫아 다른 앱이 복사·압축해도 안전하게 하고, PC(USB)에서 보이도록 스캔 요청 */
    synchronized void pause() {
        if (db == null) return;
        closeDb();
        scan(new File(folder, DB_NAME));
    }

    private void closeDb() {
        if (db != null) db.close();
        db = null;
    }

    // ── 장부 사용 ──────────────────────────────────────────────

    synchronized <T> T withDb(DbCall<T> call) throws Exception {
        // 파일 선택기 등에서 돌아오면 onResume보다 먼저 불릴 수 있어, 닫혀 있으면 다시 연다
        if (db == null && folder != null) resume();
        if (db == null) throw new IllegalStateException("장부가 열려 있지 않습니다.");
        T result = call.run(db);
        rememberState();
        return result;
    }

    synchronized String folderPath() {
        return folder == null ? null : folder.getPath();
    }

    private void rememberState() {
        File dbFile = new File(folder, DB_NAME);
        knownModified = dbFile.lastModified();
        knownLength = dbFile.length();
    }

    // ── 백업 ───────────────────────────────────────────────────

    /** 현재 장부를 backups/data_날짜_시분.json(웹 형식, 압축)으로 저장하고 파일명을 돌려준다 */
    synchronized String createBackup() throws Exception {
        return createBackup("data_" + stamp() + ".json");
    }

    /** 화면에서 확인창에 보여준 파일명 그대로 백업한다 (같은 이름이 있으면 덮어씀) */
    synchronized String createBackup(String name) throws Exception {
        if (!BACKUP_NAME.matcher(name).matches()) throw new IllegalArgumentException("허용되지 않은 파일명입니다: " + name);
        String json = withDb(LedgerJson::fromDb);
        writeBackup(folder, name, json);
        return name;
    }

    // backups/에 임시 파일로 쓴 뒤 바꿔치기 (쓰는 도중 꺼져도 반쯤 쓴 백업이 남지 않게)
    private void writeBackup(File ledgerFolder, String name, String json) throws IOException {
        File dir = new File(ledgerFolder, BACKUP_DIR);
        dir.mkdirs();
        File target = new File(dir, name);
        File tmp = new File(dir, name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        scan(target);
    }

    /** backups/의 백업 파일 [{name, modified}] (최신 이름 먼저). 웹 버전 백업(data_날짜.json)도 포함 */
    synchronized JSONArray backups() throws JSONException {
        File[] files = new File(folder, BACKUP_DIR).listFiles((dir, name) -> BACKUP_NAME.matcher(name).matches());
        List<File> list = new ArrayList<>();
        if (files != null) for (File f : files) list.add(f);
        list.sort((a, b) -> b.getName().compareTo(a.getName()));
        JSONArray result = new JSONArray();
        for (File f : list) result.put(new JSONObject().put("name", f.getName()).put("modified", f.lastModified()));
        return result;
    }

    synchronized byte[] readBackup(String name) throws IOException {
        if (!BACKUP_NAME.matcher(name).matches()) throw new IllegalArgumentException("허용되지 않은 파일명입니다: " + name);
        return Files.readAllBytes(new File(new File(folder, BACKUP_DIR), name).toPath());
    }

    // ── 공용 ───────────────────────────────────────────────────

    private JSONObject status(String status) throws JSONException {
        return new JSONObject().put("status", status).put("folder", folder == null ? JSONObject.NULL : folder.getPath());
    }

    private void scan(File file) {
        MediaScannerConnection.scanFile(context, new String[]{file.getPath()}, null, null);
    }

    private static void copy(File from, File to) throws IOException {
        File tmp = new File(to.getPath() + ".tmp");
        Files.copy(from.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.KOREA).format(new Date());
    }
}
