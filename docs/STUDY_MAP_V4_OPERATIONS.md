# 스터디맵 V4 운영과 복구

## 서비스 구성

- 웹의 `/study`는 스터디맵 입구와 학습 기록·스터디 LOG를 제공한다. 지도는 `/study/map`을 사용한다. 검토 링크에는 `draft` 파라미터를 쓴다.
- 기존 API의 `/api/study/map`은 현재 로그인 사용자로만 지도, 노드 이력, 연결 자료와 코치 버전, 초안과 반영 이력을 조회·저장한다. PostgreSQL의 V157이 지도 전용 테이블을 추가한다.
- 기존 학습 원장, 학습 자료, 파일 저장소, 공부 기록 수집기와 스터디 LOG는 해당 기존 엔드포인트를 사용한다. 문제집 발행, 워커의 쓰기, 수동 계획과 세션에 종속된 제출 경로는 종료됐다. 기존 파일 다운로드 계약과 INDEX 경로는 유지한다.
- ORBIT의 새 도구는 `study_get_map_context`와 `study_propose_map_changes`다. OAuth에서 `orbit:read:study-map`, `orbit:propose:study-map`을 각각 승인한 연결에서 사용한다. `orbit:read`는 기존 원격 MCP 연결에 필요한 기본 범위다. 초안 도구 결과가 제공하는 검토 URL을 로그인한 웹에서 연다.
- ChatGPT에서 지도 전용 연결만 추가할 때 ORBIT의 `/mcp/study-map` 주소를 사용한다. 이 리소스는 스터디맵 도구 두 개와 해당 범위만 광고한다. 지도 전용 토큰의 대상은 이 주소로 한정된다.
- 웹에서 보는 검토 메모는 기본적으로 개인용이다. GPT와 공유하려면 사용자가 해당 내용을 대화에 직접 제공한다. 검토를 시작할 때 지도·노드·초안 ID를 웹에서 복사할 수 있다.

## 배포

1. DEV와 PROD에서 원격 브랜치와 서비스에 실제 적용된 SHA, Flyway 이력, 최근 백업 성공 상태를 확인한다. V157이 다른 변경에서 사용됐으면 파일을 적용하기 전에 충돌을 해결한다.
2. 환경별로 API를 먼저 배포하고 Flyway 성공, 헬스와 소유자 인증을 확인한다. 웹과 MCP는 검증한 소스 커밋으로 배포한다. API가 비활성일 때 웹은 편집 입력을 유지하고 실패를 표시한다. 기존 문제집 스케줄은 비활성 상태를 유지한다.
3. DEV에서 별도 합성 데이터로 검토, 재시도, 원본 보존을 검증한다. PROD에서는 소유자 로그인 후 읽기와 기존 링크를 점검하고 동일 범위의 학습 원장·LOG·자료·첨부를 비교한다.
4. 스터디맵 API 운영 경로를 장애 시에만 제한하고, 웹과 MCP를 마지막으로 검증한 호환 소스로 되돌리거나 전진 수정한다. V157 데이터는 남긴다. API를 롤백하는 경우 문제집 쓰기 차단과 발행 설정을 유지하는 호환 버전을 사용한다.

## 개인 서버 실행

- 같은 소스 SHA에서 Java 21과 Gradle wrapper로 `backend/gradlew bootJar`를, 프런트엔드 잠금 파일로 `npm ci`와 `npm run build`를 실행한다. 서버는 운영 프로필을 사용해 Spring API와 Next.js를 각각 실행한다.
- 검증용 PostgreSQL과 인증 인스턴스를 먼저 준비한다. 기존 POS는 인증 사용자 ID를 외래 키로 쓰므로 정상 운영 프로필의 사용자 공급과 `auth.users`가 같은 ID를 가리키도록 구성한다. 프로덕션 데이터가 필요한 별도 이전은 확인된 사용자·DB·첨부 저장소에서 계획한다.
- API에 `SPRING_PROFILES_ACTIVE=prod`, `PROD_DB_URL`, `PROD_DB_USERNAME`, `PROD_DB_PASSWORD`, `SUPABASE_JWT_ISSUER`, `SUPABASE_JWKS_URI`, `APP_CORS_ALLOWED_ORIGINS`를 기존 POS 운영 계약에 맞춰 주입한다. 기존 첨부 저장 설정도 같은 환경 소스에 맞춘다. 워크북 자동발행 중단을 유지한다.
- 웹 빌드 시 `NEXT_PUBLIC_APP_ENV=prod`, `NEXT_PUBLIC_API_BASE_URL`, `NEXT_PUBLIC_SUPABASE_URL`, `NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY`를 해당 환경으로 설정한다. 역방향 프록시는 HTTPS와 업로드 크기 제한을 설정하고 `/study/map`과 로그인 복귀 경로를 원래 쿼리와 함께 전달한다. 인증 콜백에 정확한 웹 원점을 등록한다.
- 앱 자격증명은 호스트 비밀 저장소에서 주입한다. DB 및 비공개 첨부를 암호화해 별도 위치에 백업하고, 격리 대상에서 복원과 읽기를 확인한다. 실제 운영에 연결하기 전 마이그레이션 버전, 이전 원장의 소유자·시간 합계·스레드와 파일 읽기를 비교한다.
- MCP는 기존 정해진 Railway 원점에서 검증한다. 개인 서버라면 운영 원점과 OAuth 등록이 확정된 뒤 별도 릴리스에서 해당 원점을 명시적으로 설정하고 검증한다. 웹의 편집·자료·기존 기록 열기는 독립적으로 작동한다.

## 격리 검증

로컬 QA는 독립 PostgreSQL에서 `study_map_v4_verify` DB와 `auth.users`에 합성 사용자
`ea1ea3b6-4a97-4828-b5cc-27edccdd8d25`를 만들고, API를 루프백 3876에서 개발 프로필로 기동한 뒤
`node qa/study-map-v4-local.mjs`를 실행한다. 실제 사용자 기록이나 호스팅 DB를 이 실행에 연결하지 않는다.
측정 원장 및 문제집 차단 회귀는 기존 자바 시험을 함께 사용한다.
