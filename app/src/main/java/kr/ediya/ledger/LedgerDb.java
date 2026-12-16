package kr.ediya.ledger;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.UUID;

/**
 * 장부 DB(SQLite). 변경은 장부 폴더의 ledger.db와 앱 내부 사본(mirror.db)에 같은 내용으로 적용한다.
 * 읽기는 장부(main)에서만 한다. 사본 적용이 실패해도 장부 저장은 유효하며, 사본은 다음 시작 때 다시 맞춘다.
 */
final class LedgerDb {

    private static final String SCHEMA_CUSTOMERS =
            "CREATE TABLE IF NOT EXISTS customers ("
                    + " id TEXT PRIMARY KEY,"
                    + " name TEXT NOT NULL,"
                    + " phone TEXT,"
                    + " deleted INTEGER NOT NULL DEFAULT 0,"
                    + " deleted_at TEXT,"
                    + " balance INTEGER NOT NULL DEFAULT 0)";
    private static final String SCHEMA_LOGS =
            "CREATE TABLE IF NOT EXISTS logs ("
                    + " id TEXT PRIMARY KEY,"
                    + " customer_id TEXT NOT NULL REFERENCES customers(id),"
                    + " type TEXT NOT NULL CHECK (type IN ('charge', 'deduct')),"
                    + " date TEXT NOT NULL,"
                    + " order_text TEXT NOT NULL,"
                    + " amount INTEGER NOT NULL)";
    private static final String SCHEMA_LOGS_INDEX =
            "CREATE INDEX IF NOT EXISTS logs_customer_date ON logs(customer_id, date)";
    // 장부 식별용: ledger_id(장부를 처음 만들 때 한 번 정함), revision(저장할 때마다 +1).
    // 장부 폴더의 ledger.db와 앱 사본이 같은 장부의 같은 시점인지 비교하는 데 쓴다 (LedgerFolder 참고)
    private static final String SCHEMA_META =
            "CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)";
    private static final String BUMP_REVISION =
            "UPDATE meta SET value = CAST(value AS INTEGER) + 1 WHERE key = 'revision'";

    // 잔액은 기록 합계를 그대로 다시 계산한다 (증감 누적보다 어긋날 일이 없고, 인덱스로 해당 고객 기록만 읽는다)
    private static final String RECALC_BALANCE =
            "UPDATE customers SET balance = (SELECT COALESCE(SUM(CASE type WHEN 'charge' THEN amount ELSE -amount END), 0)"
                    + " FROM logs WHERE customer_id = customers.id) WHERE id = ?";
    private static final String RECALC_ALL_BALANCES =
            "UPDATE customers SET balance = (SELECT COALESCE(SUM(CASE type WHEN 'charge' THEN amount ELSE -amount END), 0)"
                    + " FROM logs WHERE customer_id = customers.id)";

    private interface Change {
        void apply(SQLiteDatabase db);
    }

    private final SQLiteDatabase main;
    private SQLiteDatabase mirror; // 없거나 실패하면 null

    LedgerDb(SQLiteDatabase main, SQLiteDatabase mirror) {
        this.main = main;
        this.mirror = mirror;
    }

    /**
     * 롤백 저널(DELETE) 모드로 연다: 저장이 끝나면 DB 파일 하나로 완결되어 앱이 켜져 있어도 복사할 수 있다.
     * (안드로이드 기본값인 WAL은 -wal 파일에 변경이 남아 파일만 복사하면 최신 내용이 빠질 수 있다)
     */
    static SQLiteDatabase open(File file) {
        SQLiteDatabase.OpenParams params = new SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY)
                .setJournalMode("DELETE")
                .setSynchronousMode("FULL")
                .build();
        SQLiteDatabase db = SQLiteDatabase.openDatabase(file, params);
        db.execSQL(SCHEMA_CUSTOMERS);
        db.execSQL(SCHEMA_LOGS);
        db.execSQL(SCHEMA_LOGS_INDEX);
        db.execSQL(SCHEMA_META);
        return db;
    }

    /**
     * 장부 ID·변경 번호가 없으면 만든다 (새 장부, 또는 이 기능 이전에 만든 장부).
     * 사본에는 부르지 않는다 — 사본의 값은 항상 장부에서 복사해 온 것이어야 비교가 의미 있다.
     */
    static void ensureMeta(SQLiteDatabase db) {
        db.execSQL("INSERT OR IGNORE INTO meta (key, value) VALUES ('ledger_id', ?)", new Object[]{UUID.randomUUID().toString()});
        db.execSQL("INSERT OR IGNORE INTO meta (key, value) VALUES ('revision', '0')");
    }

    /** 장부 ID (없으면 null) */
    static String ledgerId(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT value FROM meta WHERE key = 'ledger_id'", null)) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    /** 변경 번호 (없으면 -1) */
    static long revision(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'revision'", null)) {
            return c.moveToFirst() ? c.getLong(0) : -1;
        }
    }

    /** 선택 팝업에 보여줄 요약 {customers, logs, lastDate} */
    static JSONObject summary(SQLiteDatabase db) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT (SELECT COUNT(*) FROM customers), COUNT(*), MAX(date) FROM logs", null)) {
            c.moveToFirst();
            return new JSONObject()
                    .put("customers", c.getInt(0))
                    .put("logs", c.getInt(1))
                    .put("lastDate", c.isNull(2) ? "" : c.getString(2));
        }
    }

    /** 파일이 SQLite DB로 온전한지 확인 (손상 시 false) */
    static boolean isHealthy(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("PRAGMA quick_check", null)) {
            return c.moveToFirst() && "ok".equals(c.getString(0));
        }
    }

    void close() {
        main.close();
        if (mirror != null) mirror.close();
    }

    // ── 읽기 ───────────────────────────────────────────────────

    JSONArray customers() throws JSONException {
        JSONArray result = new JSONArray();
        try (Cursor c = main.rawQuery("SELECT id, name, phone, deleted, deleted_at, balance FROM customers ORDER BY rowid", null)) {
            while (c.moveToNext()) result.put(customerJson(c));
        }
        return result;
    }

    JSONObject customer(String id) throws JSONException {
        try (Cursor c = main.rawQuery("SELECT id, name, phone, deleted, deleted_at, balance FROM customers WHERE id = ?", new String[]{id})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("고객을 찾을 수 없습니다: " + id);
            return customerJson(c);
        }
    }

    /** 고객 기록 (시간순) */
    JSONArray logs(String customerId) throws JSONException {
        JSONArray result = new JSONArray();
        try (Cursor c = main.rawQuery("SELECT id, type, date, order_text, amount FROM logs WHERE customer_id = ? ORDER BY date, rowid",
                new String[]{customerId})) {
            while (c.moveToNext()) {
                result.put(new JSONObject()
                        .put("id", c.getString(0))
                        .put("type", c.getString(1))
                        .put("date", c.getString(2))
                        .put("order", c.getString(3))
                        .put("amount", c.getLong(4)));
            }
        }
        return result;
    }

    int customerCount() {
        try (Cursor c = main.rawQuery("SELECT COUNT(*) FROM customers", null)) {
            c.moveToFirst();
            return c.getInt(0);
        }
    }

    /** 전체 장부를 고객 순서·기록 시간순으로 한 번에 읽는다 (백업용). 기록 없는 고객도 포함 */
    Cursor allRows() {
        return main.rawQuery("SELECT c.id, c.name, c.phone, c.deleted, c.deleted_at,"
                + " l.id, l.type, l.date, l.order_text, l.amount"
                + " FROM customers c LEFT JOIN logs l ON l.customer_id = c.id"
                + " ORDER BY c.rowid, l.date, l.rowid", null);
    }

    private static JSONObject customerJson(Cursor c) throws JSONException {
        JSONObject o = new JSONObject()
                .put("id", c.getString(0))
                .put("name", c.getString(1))
                .put("deleted", c.getInt(3) == 1)
                .put("balance", c.getLong(5));
        if (!c.isNull(2)) o.put("phone", c.getString(2));
        if (!c.isNull(4)) o.put("deletedAt", c.getString(4));
        return o;
    }

    // ── 변경 (장부·사본 동시 적용) ─────────────────────────────

    JSONObject addCustomer(String name, String phone, long amount, String date) throws JSONException {
        String id = newId("c");
        String logId = newId("l");
        write(db -> {
            ContentValues customer = new ContentValues();
            customer.put("id", id);
            customer.put("name", name);
            customer.put("phone", emptyToNull(phone));
            db.insertOrThrow("customers", null, customer);
            insertLog(db, logId, id, "charge", date, "선결제 충전", amount);
            db.execSQL(RECALC_BALANCE, new Object[]{id});
        });
        return customer(id);
    }

    JSONObject updateCustomer(String id, String name, String phone) throws JSONException {
        write(db -> {
            ContentValues values = new ContentValues();
            values.put("name", name);
            values.put("phone", emptyToNull(phone));
            requireOne(db.update("customers", values, "id = ?", new String[]{id}), id);
        });
        return customer(id);
    }

    JSONObject setCustomerDeleted(String id, boolean deleted, String date) throws JSONException {
        write(db -> {
            ContentValues values = new ContentValues();
            values.put("deleted", deleted ? 1 : 0);
            values.put("deleted_at", deleted ? date : null);
            requireOne(db.update("customers", values, "id = ?", new String[]{id}), id);
        });
        return customer(id);
    }

    JSONObject addLog(String customerId, String type, String order, long amount, String date) throws JSONException {
        String logId = newId("l");
        write(db -> {
            insertLog(db, logId, customerId, type, date, order, amount);
            db.execSQL(RECALC_BALANCE, new Object[]{customerId});
        });
        return customer(customerId);
    }

    JSONObject updateLog(String logId, String order, long amount) throws JSONException {
        String customerId = customerOfLog(logId);
        write(db -> {
            ContentValues values = new ContentValues();
            values.put("order_text", order);
            values.put("amount", amount);
            requireOne(db.update("logs", values, "id = ?", new String[]{logId}), logId);
            db.execSQL(RECALC_BALANCE, new Object[]{customerId});
        });
        return customer(customerId);
    }

    JSONObject deleteLog(String logId) throws JSONException {
        String customerId = customerOfLog(logId);
        write(db -> {
            requireOne(db.delete("logs", "id = ?", new String[]{logId}), logId);
            db.execSQL(RECALC_BALANCE, new Object[]{customerId});
        });
        return customer(customerId);
    }

    /** 업로드: 장부 전체를 교체한다 (한 트랜잭션 — 중간에 실패하면 기존 장부 그대로) */
    void replaceAll(List<LedgerJson.Customer> customers) {
        write(db -> {
            db.delete("logs", null, null);
            db.delete("customers", null, null);
            for (LedgerJson.Customer c : customers) {
                ContentValues values = new ContentValues();
                values.put("id", c.id);
                values.put("name", c.name);
                values.put("phone", emptyToNull(c.phone));
                values.put("deleted", c.deleted ? 1 : 0);
                values.put("deleted_at", c.deletedAt);
                db.insertOrThrow("customers", null, values);
                for (LedgerJson.Log l : c.logs) {
                    insertLog(db, l.id, c.id, l.type, l.date, l.order, l.amount);
                }
            }
            db.execSQL(RECALC_ALL_BALANCES);
        });
    }

    private void write(Change change) {
        inTransaction(main, change);
        if (mirror == null) return;
        try {
            inTransaction(mirror, change);
        } catch (RuntimeException e) {
            // 사본은 복구용 보조 장치 — 실패하면 이번 실행 동안은 쓰지 않고, 다음 시작 때 장부에서 다시 복사한다
            mirror.close();
            mirror = null;
        }
    }

    private static void inTransaction(SQLiteDatabase db, Change change) {
        db.beginTransaction();
        try {
            change.apply(db);
            db.execSQL(BUMP_REVISION); // 장부·사본 모두 같은 변경에서 같은 번호로 오른다
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static void insertLog(SQLiteDatabase db, String id, String customerId, String type, String date, String order, long amount) {
        if (!"charge".equals(type) && !"deduct".equals(type)) {
            throw new IllegalArgumentException("기록 종류가 올바르지 않습니다: " + type);
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("customer_id", customerId);
        values.put("type", type);
        values.put("date", date);
        values.put("order_text", order);
        values.put("amount", amount);
        db.insertOrThrow("logs", null, values);
    }

    private String customerOfLog(String logId) {
        try (Cursor c = main.rawQuery("SELECT customer_id FROM logs WHERE id = ?", new String[]{logId})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("기록을 찾을 수 없습니다: " + logId);
            return c.getString(0);
        }
    }

    private static void requireOne(int affected, String id) {
        if (affected != 1) throw new IllegalArgumentException("대상을 찾을 수 없습니다: " + id);
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    // 웹 버전과 같은 형식의 id (c-xxxxxxxx / l-xxxxxxxx)
    static String newId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
