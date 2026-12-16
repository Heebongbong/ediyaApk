# ☕ 선결제 장부 — 안드로이드 앱

매장 고객의 선결제 충전금과 사용 내역을 기록·관리하는 **오프라인 안드로이드 장부 앱**입니다.
장부는 기기의 **장부 폴더**에 SQLite DB 파일(`ledger.db`)로 저장되어, 앱을 지우거나 다시 설치해도 그대로 남습니다.

- 서버·인터넷 연결 없음 (인터넷 권한을 요청하지 않습니다)
- 저장소에는 **데이터가 포함되어 있지 않습니다.** 설치 후 빈 장부로 시작하거나, 기존 장부 파일(JSON)을 업로드해 가져옵니다.

## 주요 기능

- 고객 목록·검색·정렬, 잔액 합계 (외상은 빨간색으로 표시)
- 차감 / 충전 기록, 기록 수정·삭제
- 고객 등록·정보 수정, 삭제(보관)·복구
- 고객별 사용 내역과 시점별 잔액
- 백업 생성 (장부 폴더 `backups/`에 JSON), 백업 파일을 JSON·CSV로 원하는 위치에 저장
- 업로드: 장부 JSON 파일을 골라 현재 장부를 교체 (교체 전 자동 백업)
- 장부 폴더 지정·변경

## 요구 사항

- Android 11 이상
- 권한: **모든 파일에 대한 접근** — 장부 폴더를 앱 밖에 두고 직접 읽고 쓰기 위해 사용합니다.
  매장용으로 직접 설치(APK)하는 앱이며 Play 스토어 배포 대상이 아닙니다.

## 설치와 첫 실행

1. APK 설치 (설정에서 "출처를 알 수 없는 앱 설치" 허용이 필요할 수 있습니다)
2. 앱 실행 → **권한 허용하러 가기** → "모든 파일에 대한 접근 허용" → 돌아오기
3. **기본 폴더 사용**(`내장 저장공간/Download/이디야장부`) 또는 **다른 폴더 선택**
   - 폴더나 장부 파일이 없으면 앱이 자동으로 만들고 빈 장부로 시작합니다.
   - 폴더에 `ledger.db`가 이미 있으면 그 장부로 이어서 시작합니다.
4. 기존 장부가 있다면 오른쪽 위 **업로드** 버튼으로 장부 JSON 파일을 선택합니다.

## 업데이트

새 APK를 설치하면 **기존 앱 위에 덮어 설치(업데이트)** 되며, 장부·폴더 설정·권한이 그대로 유지됩니다.
덮어 설치가 되려면 다음 두 가지를 지켜야 합니다.

| 조건 | 내용 |
|---|---|
| **같은 서명 키** | 모든 릴리스를 같은 키스토어로 서명해야 합니다. 키가 다르면 "앱이 설치되지 않았습니다"가 뜨고, 삭제 후 다시 설치해야 합니다. **키스토어를 잃어버리면 이후 업데이트가 불가능**하니 안전한 곳에 따로 보관하세요. |
| **버전 코드 증가** | 릴리스마다 `app/build.gradle`의 `versionCode`를 1 이상 올리고 `versionName`을 바꿉니다. 낮은 버전으로는 덮어 설치되지 않습니다. |

- 디버그 빌드는 PC마다 다른 디버그 키로 서명되므로, 디버그 APK와 릴리스 APK는 서로 덮어 설치되지 않습니다.
  디버그 빌드를 쓰던 기기를 릴리스 빌드로 바꿀 때는 **한 번만** 삭제 후 설치하고, 장부 폴더를 다시 지정하면 됩니다(장부 파일은 폴더에 그대로 남아 있습니다).
- 혹시 삭제 후 다시 설치하게 되더라도 장부는 장부 폴더에 남아 있으므로, 같은 폴더를 지정하면 이어서 쓸 수 있습니다.

## 빌드

Android SDK(platform 35)와 JDK 17 이상이 필요합니다.
SDK 경로는 `local.properties`의 `sdk.dir` 또는 환경 변수 `ANDROID_HOME`으로 지정합니다(Android Studio로 열면 자동 생성).

```bash
./gradlew assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease    # dist/ediya-ledger-v<버전>.apk (서명 설정 시)
```

### 릴리스 서명 설정

서명 정보는 저장소에 올리지 않습니다. 프로젝트 루트에 키스토어와 `keystore.properties`를 두면 릴리스 빌드에 자동으로 서명됩니다(둘 다 `.gitignore` 대상).
`keystore.properties`가 없으면 서명되지 않은 `app-release-unsigned.apk`가 만들어집니다.

1. 키스토어 생성 (최초 1회, 이후 계속 같은 파일 사용)
   ```bash
   keytool -genkeypair -keystore release.jks -alias ledger -keyalg RSA -keysize 2048 -validity 10000
   ```
2. 프로젝트 루트에 `keystore.properties` 작성
   ```properties
   storeFile=release.jks
   storePassword=키스토어 비밀번호
   keyAlias=ledger
   keyPassword=키 비밀번호
   ```
3. `./gradlew assembleRelease`

## 데이터 저장 구조

```
장부 폴더/ (기본: 내장 저장공간/Download/이디야장부)
├─ ledger.db                        현재 장부 (SQLite)
└─ backups/
   └─ data_YYYY-MM-DD_HHmm.json     백업 (장부 JSON 형식, 공백 없는 압축 JSON)

앱 내부 (앱 삭제 시 함께 삭제)
└─ databases/mirror.db              ledger.db의 사본 (복구용)
```

- 장부를 다른 기기로 옮기거나 폴더를 바꾸려면 `ledger.db`를 새 폴더에 복사한 뒤, 앱에서 그 폴더를 지정합니다.
  지정한 폴더에 `ledger.db`가 없으면 빈 장부로 시작합니다.
- 장부 폴더를 구글 드라이브 자동 동기화 폴더처럼 다른 앱이 계속 쓰는 위치에 두지 마세요. 동기화가 필요하면 백업 JSON을 사용합니다.

### 장부 JSON 형식 (업로드·백업)

```json
{"customers":[{"id":"c-1a2b3c4d","name":"홍길동","phone":"010-0000-0000",
  "deleted":false,"logs":[{"id":"l-5e6f7a8b","type":"charge","date":"2026-01-01 09:00","order":"선결제 충전","amount":50000}]}]}
```

- `type`: `charge`(충전) / `deduct`(차감), `date`: `YYYY-MM-DD HH:mm`
- 삭제된 고객은 `"deleted":true, "deletedAt":"…"`
- 들여쓰기 여부와 상관없이 업로드할 수 있습니다.

## 설계

### 앱 시작 흐름

```
권한 없음 ─────────────────→ [안내 화면] 모든 파일 접근 허용 → 돌아오면 다시 확인
폴더 미지정 (첫 실행·재설치) → [폴더 지정 화면] 기본 폴더 사용 / 다른 폴더 선택
폴더 지정됨
 ├─ 저장소 자체가 없음 (SD카드 제거 등) → [폴더 지정 화면] 안내 (새로 만들지 않음)
 ├─ 폴더가 없음 (외부에서 삭제)        → 폴더 다시 생성 ┐
 ├─ ledger.db 없음                      ───────────────┴→ 사본(mirror.db)이 이 폴더의 사본이면 복구 + 알림
 │                                                         사본이 없으면 빈 장부 생성 (assets/data_init.json)
 ├─ ledger.db 손상                      → ledger.db.broken-날짜시분 으로 보존 → 사본으로 복구 + 알림
 │                                         사본도 없으면 [폴더 지정 화면]에 안내 (손상 파일은 건드리지 않음)
 └─ 정상                                → 사본과 비교 (아래 표)
```

앱 시작 때와, 앱이 다시 화면에 올 때 `ledger.db`가 밖에서 바뀌어 있으면 같은 흐름을 거칩니다.

### 장부 파일 ↔ 사본 비교

`ledger.db`와 사본에는 **장부 ID**(장부를 처음 만들 때 한 번 정함)와 **변경 번호**(저장할 때마다 +1, 장부·사본이 같은 트랜잭션에서 함께 오름)가 들어 있습니다.

| 비교 결과 | 의미 | 처리 |
|---|---|---|
| ID 같음, 번호 같음 | 정상 | 그대로 시작 (복사 없음) |
| ID 같음, 폴더 쪽 번호가 큼 / 사본 없음 | 사본 쓰기 실패 등 — 폴더가 최신 | 사본을 폴더 기준으로 갱신 (팝업 없음) |
| ID 같음, **폴더 쪽 번호가 작음** | 폴더 파일이 예전 상태로 되돌려짐 | **선택 화면** |
| **ID 다름** | 폴더에 다른 장부 파일이 들어옴 | **선택 화면** |

선택 화면은 양쪽의 고객 수·기록 수·마지막 기록 일시를 보여주며, 어느 쪽을 골라도 다른 쪽은 파일로 남깁니다.

- **폴더 파일 사용**: 이전 사본을 `backups/data_날짜_시분_mirror.json`으로 저장한 뒤 사본을 폴더 기준으로 맞춤
- **사본으로 되돌리기**: 폴더 파일을 `ledger.db.replaced-날짜시분`으로 보관한 뒤 사본으로 복구

> DB 편집 도구로 `ledger.db` 내용을 직접 고치면 변경 번호가 오르지 않아 감지되지 않습니다. 장부 수정은 앱에서만 하세요.

### SQLite 스키마

```sql
customers (
  id         TEXT PRIMARY KEY,           -- c-xxxxxxxx
  name       TEXT NOT NULL,
  phone      TEXT,
  deleted    INTEGER NOT NULL DEFAULT 0, -- 소프트 삭제
  deleted_at TEXT,
  balance    INTEGER NOT NULL DEFAULT 0  -- 기록 합계. 기록을 바꿀 때 같은 트랜잭션에서 다시 계산
)
logs (
  id          TEXT PRIMARY KEY,          -- l-xxxxxxxx
  customer_id TEXT NOT NULL REFERENCES customers(id),
  type        TEXT NOT NULL CHECK (type IN ('charge', 'deduct')),
  date        TEXT NOT NULL,             -- "YYYY-MM-DD HH:mm"
  order_text  TEXT NOT NULL,
  amount      INTEGER NOT NULL
)
INDEX logs(customer_id, date)
meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)  -- ledger_id, revision
```

- 고객 목록 순서는 등록 순서(rowid)입니다.
- 저널 모드는 `DELETE`(롤백 저널): 저장이 끝나면 `ledger.db` 한 파일로 완결되어, 앱이 켜져 있어도 저장 순간만 아니면 복사·압축할 수 있습니다. 앱이 화면에서 내려가면 DB를 닫습니다.

### 저장 · 백업 · 업로드

| 동작 | 처리 |
|---|---|
| 고객 등록·수정·삭제·복구 | `customers` 1행 (등록은 최초 충전 기록 1행 포함) |
| 차감·충전·기록 수정·기록 삭제 | `logs` 1행 + 해당 고객 `balance` — 한 트랜잭션 |
| 사본 | 같은 변경을 `mirror.db`에도 적용 (실패해도 장부 저장은 유효, 다음 시작 때 변경 번호 비교로 사본을 다시 맞춤) |
| 외부 변경 감지 | 앱이 다시 화면에 올 때 `ledger.db`의 수정 시각·크기가 바뀌었으면 다시 열고 화면을 새로 그림 |
| 백업 생성 | DB → 장부 JSON(압축)을 `backups/`에 저장 |
| 업로드 | 파일 선택 → 형식 검사·요약(고객/기록 수) → 확인 → 현재 장부 자동 백업 → DB 전체 교체(한 트랜잭션) |
| 파일 저장 / CSV 저장 | 백업 파일을 시스템 저장 화면으로 내보내기 (CSV는 엑셀 호환 UTF-8 BOM) |

- 화면은 시작 시 고객 목록(잔액 포함)만 불러오고, 기록은 사용 내역·기록 수정을 열 때 해당 고객 것만 불러옵니다.
- 큰 데이터(장부 전체·업로드 파일 내용)는 화면(JS)으로 넘기지 않고 Java에서 처리합니다.

### JS ↔ Android 브리지 (`window.Android`)

| 메서드 | 반환 | 역할 |
|---|---|---|
| `start()` / `resume()` | `{status, folder, notice?, message?, changed?}` | 시작 흐름 / 화면 복귀. status: `ready` · `needsPermission` · `needsFolder` · `conflict` · `error` |
| `resolveConflict(useMirror)` | 결과 | `conflict`일 때 선택 (사본으로 되돌리기 / 폴더 파일 사용) |
| `requestPermission()` | — | 모든 파일 접근 설정 화면 열기 |
| `useDefaultFolder()` / `chooseFolder()` | 결과 / — | 기본 폴더 지정 / 폴더 선택기 (완료 후 `window.onFolderChanged(result)`) |
| `folderPath()` | 경로 | 현재 장부 폴더 |
| `customers()` / `logs(customerId)` | 목록 | 고객 목록 / 고객 기록(시간순) |
| `addCustomer` · `updateCustomer` · `setCustomerDeleted` | 고객 | 고객 변경 |
| `addLog` · `updateLog` · `deleteLog` | 고객 | 기록 변경 (잔액이 갱신된 고객을 돌려줌) |
| `createBackup()` / `backups()` | 파일명 / 목록 | 백업 생성 / 백업 목록 |
| `exportBackup(name, format)` | — | `json` / `csv` 시스템 저장 화면 |
| `pickFile()` → `window.onFilePicked(summary)` → `importPicked()` | 결과 | 업로드 |

### 파일 구성

```
app/src/main/
├─ AndroidManifest.xml          인터넷 권한 없음, 모든 파일 접근 권한, allowBackup=false
├─ java/kr/ediya/ledger/
│  ├─ MainActivity.java         WebView, JS 브리지, 권한·폴더·파일 선택/저장 화면 연결
│  ├─ LedgerFolder.java         장부 폴더 경로, 시작 흐름(생성·복구), 사본, 백업 파일
│  ├─ LedgerDb.java             SQLite 스키마와 변경 처리 (장부·사본 동시 적용)
│  └─ LedgerJson.java           장부 JSON ↔ DB 변환(업로드·백업), CSV 변환
├─ assets/
│  ├─ data_init.json            빈 장부 (새 장부 생성용)
│  └─ www/                      화면 (HTML·CSS·JS, WebView로 표시)
└─ res/                         앱 이름, 테마, 아이콘
```

## 라이선스

[MIT License](LICENSE) — 소스를 자유롭게 사용·수정·배포할 수 있으며, 저작권 표시와 라이선스 문구를 함께 포함해야 합니다. 소프트웨어는 있는 그대로 제공되며 어떠한 보증도 하지 않습니다.

- 이 저장소에는 서명 키와 장부 데이터가 포함되어 있지 않습니다. 소스를 받아 빌드한 APK는 빌드한 사람의 키로 서명되므로, 기존에 설치된 앱을 덮어 업데이트할 수 없습니다.
- 앱 이름·아이콘에 쓰인 상호(브랜드)는 라이선스 대상이 아니며, 각 상표권자에게 권리가 있습니다.
