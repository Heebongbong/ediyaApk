package kr.ediya.ledger;

import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 웹 버전 data.json 형식 ↔ 장부 DB 변환 (업로드·백업), 백업 파일 → CSV 변환.
 *
 * <pre>
 * {"customers":[{"id","name","phone"?,"deleted"?,"deletedAt"?,
 *                "logs":[{"id","type":"charge|deduct","date","order","amount"}]}]}
 * </pre>
 */
final class LedgerJson {

    static final class Customer {
        String id, name, phone, deletedAt;
        boolean deleted;
        final List<Log> logs = new ArrayList<>();
    }

    static final class Log {
        String id, type, date, order;
        long amount;
    }

    private LedgerJson() {
    }

    // ── JSON → 장부 (업로드) ───────────────────────────────────

    /** 웹 data.json / 백업 JSON을 읽어 검사한다. 형식이 맞지 않으면 사용자에게 보여줄 문구로 예외를 던진다. */
    static List<Customer> parse(String text) {
        JSONArray list;
        try {
            list = new JSONObject(text).getJSONArray("customers");
        } catch (JSONException e) {
            throw new IllegalArgumentException("장부 파일이 아닙니다. data.json 또는 백업 파일을 선택해주세요.");
        }

        List<Customer> result = new ArrayList<>();
        Set<String> customerIds = new HashSet<>();
        Set<String> logIds = new HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) throw invalid(i + 1 + "번째 고객 정보가 올바르지 않습니다.");
            Customer c = new Customer();
            c.id = o.optString("id", LedgerDb.newId("c"));
            c.name = o.optString("name", "").trim();
            if (c.name.isEmpty()) throw invalid(i + 1 + "번째 고객의 이름이 없습니다.");
            if (!customerIds.add(c.id)) throw invalid("고객 id가 중복됩니다: " + c.id);
            c.phone = o.optString("phone", null);
            c.deleted = o.optBoolean("deleted", false);
            c.deletedAt = c.deleted ? o.optString("deletedAt", null) : null;

            JSONArray logs = o.optJSONArray("logs");
            for (int j = 0; logs != null && j < logs.length(); j++) {
                JSONObject lo = logs.optJSONObject(j);
                Log l = new Log();
                l.id = lo == null ? null : lo.optString("id", LedgerDb.newId("l"));
                l.type = lo == null ? null : lo.optString("type");
                l.date = lo == null ? null : lo.optString("date", null);
                if (l.id == null || (!"charge".equals(l.type) && !"deduct".equals(l.type)) || l.date == null
                        || !(lo.opt("amount") instanceof Number)) {
                    throw invalid(c.name + " 고객의 " + (j + 1) + "번째 기록이 올바르지 않습니다.");
                }
                if (!logIds.add(l.id)) throw invalid("기록 id가 중복됩니다: " + l.id);
                l.amount = Math.round(lo.optDouble("amount"));
                l.order = lo.optString("order", "");
                if (l.order.isEmpty()) l.order = "charge".equals(l.type) ? "선결제 충전" : "선결제 금액 사용";
                c.logs.add(l);
            }
            result.add(c);
        }
        return result;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("장부 파일 형식이 올바르지 않습니다.\n" + message);
    }

    // ── 장부 → JSON (백업) ─────────────────────────────────────

    /** 장부 전체를 웹 data.json 형식의 압축 JSON(공백·줄바꿈 없음)으로 만든다. */
    static String fromDb(LedgerDb db) throws JSONException {
        JSONArray customers = new JSONArray();
        JSONObject current = null;
        try (Cursor c = db.allRows()) {
            while (c.moveToNext()) {
                String id = c.getString(0);
                if (current == null || !current.getString("id").equals(id)) {
                    current = new JSONObject().put("id", id).put("name", c.getString(1));
                    if (!c.isNull(2)) current.put("phone", c.getString(2));
                    if (c.getInt(3) == 1) current.put("deleted", true).put("deletedAt", c.isNull(4) ? "" : c.getString(4));
                    current.put("logs", new JSONArray());
                    customers.put(current);
                }
                if (c.isNull(5)) continue; // 기록 없는 고객
                current.getJSONArray("logs").put(new JSONObject()
                        .put("id", c.getString(5))
                        .put("type", c.getString(6))
                        .put("date", c.getString(7))
                        .put("order", c.getString(8))
                        .put("amount", c.getLong(9)));
            }
        }
        return new JSONObject().put("customers", customers).toString();
    }

    // ── 백업 JSON → CSV ────────────────────────────────────────

    /** 고객명·연락처·날짜·구분·내용·금액·잔액. 잔액은 시간순 누적, 엑셀 한글 호환을 위해 UTF-8 BOM 포함 */
    static String toCsv(String jsonText) {
        StringBuilder sb = new StringBuilder("﻿");
        appendRow(sb, "고객명", "연락처", "날짜", "구분", "내용", "금액", "잔액");
        for (Customer c : parse(jsonText)) {
            List<Log> logs = new ArrayList<>(c.logs);
            logs.sort(Comparator.comparing(l -> l.date));
            long balance = 0;
            for (Log l : logs) {
                long signed = "charge".equals(l.type) ? l.amount : -l.amount;
                balance += signed;
                appendRow(sb, c.name, c.phone == null ? "" : c.phone, l.date,
                        "charge".equals(l.type) ? "충전" : "차감", l.order, signed, balance);
            }
        }
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, Object... cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) sb.append(',');
            String s = String.valueOf(cells[i]);
            // 텍스트가 수식 문자(=, +, -, @ 등)로 시작하면 엑셀 수식 실행(CSV Injection) 방지
            if (cells[i] instanceof String && !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
            sb.append('"').append(s.replace("\"", "\"\"")).append('"');
        }
        sb.append("\r\n");
    }
}
