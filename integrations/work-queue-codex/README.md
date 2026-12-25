
# Codex 작업큐 훅

기존 Codex 세션과 예전 작업큐의 로컬 버퍼를 재생하지 않는다. 이 어댑터는 로컬 Codex 훅으로만 실행되며 별도의 수집 프로세스를 상주시킬 필요가 없다.

```text
python -B integrations/work-queue-codex/install.py <새 전용 훅 설정 경로>/hooks.json
```

유효한 HTTPS `WQ_POS_URL`과 같은 환경에 발급한 Codex 전용 `WQ_CODEX_TOKEN`을 보호된 실행 환경으로 전달하고 `WQ_CODEX_ENABLED=true`를 설정한다. 설치기는 기존 훅 파일을 교체하지 않는다. 생성한 설정을 신뢰할 수 있는 프로젝트나 사용자 설정에 승인된 방식으로 배치하고 일반 Codex `/hooks` 화면에서 검토한다. 합성 loopback 시험에만 `WQ_ALLOW_LOOPBACK=true`를 사용한다.

새 세션의 첫 입력에서 프롬프트의 시작 줄 `WQ-GOAL=<실제 UUID>`와 선택적인 `WQ-ZIP=<ZIP 절대 경로>`를 확인한다. ZIP의 루트 마커에만 접근한다. 두 형태가 충돌하거나 POS가 연결 대상을 거부하면 새 카드를 만들지 않고 원인을 표시한다. 로컬에는 접수 전 보고와 기존 요청 키만 저장하며 원본 프롬프트, 도구 로그, 인증 정보는 저장하지 않는다.

답변 종료 훅은 자동으로 완료 처리하지 않는다. 명시적 결과 요약을 전송하려면 마지막 답변의 별도 줄에 `WQ-REPORT`와 간단한 JSON을 붙인다. 필드는 `phase`, `fact`와 선택적 `request`, `work`, `result`, `evidence`, `remaining`이다. 실제 실행 기록은 작업큐에 필요한 요약만 작성한다.

합성 테스트는 이 디렉터리에서 `python -B -m unittest -v test_collector`로 실행한다. 플랫폼의 실제 첫 입력, 질문·승인 이벤트 전달, ZIP 첨부 경로와 후속 보고는 검토된 훅과 새 실제 세션에서 별도로 확인한다.
