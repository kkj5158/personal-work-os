
# 작업큐 1차 검증과 전환

POS는 새 영구 UUID·표시 번호, 발신자별 재시도 키와 미전달 영수증을 소유한다. TEAM KAFKA는 카드·자료·메모·활동 이력을 소유한다. 브라우저 보드는 데스크톱이 시작한 연결을 경유해 읽고 수정한다. 데스크톱이 오프라인이어도 POS 접수 API는 동작한다. 두 DB는 별도로 연결한다.

## 격리 개발

```powershell
docker compose -f qa/work-queue/compose.yml up -d
```

Compose는 PostgreSQL 두 개와 Kafka를 루프백에만 공개한다. 이 Compose의 계정은 합성 시험 전용이다. 이미 사용 중인 포트가 있으면 전용 설정과 명령에서 함께 변경한다.

| 설정 | POS | TEAM KAFKA |
| --- | --- | --- |
| Spring 프로필 | `dev` | `local` |
| DB | `DEV_DB_URL=jdbc:postgresql://127.0.0.1:55481/wq_pos` | `SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55482/wq_team` |
| DB 계정 | `DEV_DB_USERNAME`, `DEV_DB_PASSWORD` | `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |
| 소유자 | `APP_DEV_USER_ID`, `WQ_POS_OWNER` | `WQ_POS_OWNER` |
| 서비스 주소 | `SERVER_ADDRESS=127.0.0.1`, `SERVER_PORT=18881` | `SERVER_ADDRESS=127.0.0.1`, `SERVER_PORT=18882` |
| 작업큐 | `WQ_PHASE1_ENABLED=true`, `WQ_ENVIRONMENT=lab` | 동일 |
| 발신 자격 | `WQ_WORKER_TOKEN`, `WQ_CODEX_TOKEN` | `WQ_WORKER_TOKEN` |
| 데스크톱 연결 | `APP_DEV_ALLOWED_ORIGINS=http://127.0.0.1:13381` | `WQ_POS_URL=http://127.0.0.1:18881`, `WQ_ALLOW_LOOPBACK=true`, `WQ_KAFKA_BOOTSTRAP=127.0.0.1:19092` |

양쪽에서 `backend/gradlew bootRun`을 사용한다. 합성 계정의 UUID는 `pos-bootstrap.sql`에 있다. 포트와 DB를 확인한 뒤 POS를 먼저 실행하고 TEAM을 기동하기 전에 신규 접수와 재시도를 시험한다. POS 웹은 `NEXT_PUBLIC_APP_ENV=dev`, `NEXT_PUBLIC_API_BASE_URL=http://127.0.0.1:18881` 및 포트 13381에서 실행한다. 격리 검증은 기존 브라우저 정책에 따른다.

## 계약

- `POST /api/workflow/work-queue/events`는 사용자 접수를 저장한다. 최초 START에서만 새 ID를 발급한다. `GET /receipt?requestId=…`는 같은 요청의 현재 영수증을 제공한다.
- ORBIT의 `work_queue_observe`와 `work_queue_get_operation`은 OAuth 소유자 자격과 요청별 서명을 검증한다. 운영형 브로커의 `WQ_POS_URL`과 POS의 `WQ_ORBIT_AUDIENCE`에 동일한 고정 HTTPS origin을 설정한다. 운영·DEV 자격을 각각 준비한다. `chatgpt-project.ko.txt`는 지정 프로젝트 문구다.
- Codex 훅은 세션 최초 입력 및 후속 상태를 역할별 HTTPS 경로에서 보고한다. 명시한 ZIP 경로에서는 루트 `WQ-GOAL.txt` 하나만 읽는다. 훅 구현과 시험은 `integrations/work-queue-codex`에 있다.
- `POST /bridge/poll` 이벤트 한도는 100건이다. POS는 15초 대여 후 미확인 건을 다시 제공한다. TEAM은 수신 기록·예약 카드·Outbox 트랜잭션을 저장한 뒤 `STORED`를 보낸다. Kafka 소비기에 반영된 뒤 `APPLIED`를 보낸다. 이벤트별 영구 ID와 업무별 순번은 재전송에도 바뀌지 않는다.
- 사용자 쓰기는 TEAM 개정 번호와 요청 키를 사용한다. 접수 후 화면을 잃었거나 요청이 시간 초과되면 같은 요청 키와 본문으로 결과를 확인한다. `APPLIED`와 카드 재조회로 실제 생성과 접수를 구분한다. 완료는 사용자의 명시적 확인이 필요하다.

## 실사용과 전환

Lenovo의 인증된 고정 HTTPS 접수, 실제 Chrome 지정 프로젝트의 명시적 등록, 데스크톱 종료·재기동, Codex 새 세션 훅 신뢰와 실제 첫 입력, 양쪽 원본과 카드의 UUID 일치, 사용자 확인 완료를 각각 입증한 뒤 운영을 전환한다. 브로커·DB는 외부에 공개하지 않는다. 실장비 단계에서 정상 지연과 재기동 복구 시간을 별도로 기록한다.

1. 두 저장소의 시험된 커밋·매칭 환경·Flyway 상태와 이전 작업의 운영 준비를 확인한다. 작업큐 스키마를 적용하고 새 큐 카드가 0건인지 확인한다. 설정을 열기 전에 실사용 시험 범위와 단계별 원복 지점을 준비한다.
2. 먼저 `WQ_LEGACY_PAUSED=true`를 설정하고 이전 구 큐 확장·훅·TEAM의 구형 발신기를 비활성화한다. WQ 1차 운영 전환 뒤에도 이 값으로 이전 발신 재개를 막는다. 기존 자료를 백업하거나 새 큐에 넣는 작업은 없다.
3. POS·TEAM·MCP의 일치하는 플래그를 열고 승인된 새 업무로 최초 경로를 확인한다. 승인된 범위 내에서 설치한 새 Codex 훅을 일반 훅 검토 화면에서 신뢰한 뒤 새 세션을 사용한다. 재부팅 후 데스크톱의 Pull이 자동 복귀하는지 점검한다.
4. 이상이 생기면 새 발신을 일시 중지하고 호환 버전의 `WQ_LEGACY_PAUSED=true`를 유지한다. 데이터 스키마와 대기열을 보존한 채 코드·설정을 복귀한다. 원래 요청 키로 POS 영수증과 TEAM의 수신·반영을 대조하고 다시 연결한다.

자동 시험의 결과는 실제 Chrome 및 Codex 첫 입력 인수 결과와 따로 기록한다.

## Railway DEV 수동 업무

POS API의 `hosted-dev` 프로필에서만 `WQ_HOSTED_DEV=true`를 사용할 수 있다. `WQ_PHASE1_ENABLED=true`와 DEV 전용 `WQ_WORKER_TOKEN`으로 수동 접수와 TEAM 서비스 연결을 켠다. 기존 소유자 고정 및 Kafka 경로는 별도 모드로 유지한다.

브라우저 세션의 사용자 UUID로 보드, 접수, 영수증과 수정 요청을 격리한다. 정상 세션에서 `POST /api/workflow/work-queue/events`로 요청 UUID와 업무 내용을 보내고, `GET /api/workflow/work-queue/receipt?requestId=…`에서 그 요청을 조회한다. 요청 UUID는 업무 UUID 및 표시 ID와 별개다. 조회와 개정 번호를 쓰는 편집은 `POST /api/workflow/work-queue/relay`를 사용한다.

TEAM 서비스는 DEV 작업자 자격으로 `POST /bridge/owners`에서 처리할 소유자 목록을 받고 각 브리지 호출에 `X-Work-Queue-Owner`를 넣는다. 브리지 URL의 접두사는 `/api/workflow/work-queue`다. 접수 후 저장과 적용은 각각 확인한다. 수동 업무 모드의 ChatGPT와 Codex 접수는 비활성이다.
