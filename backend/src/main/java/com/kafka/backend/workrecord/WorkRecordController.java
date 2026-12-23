package com.kafka.backend.workrecord;

import com.kafka.backend.common.AppTimeZone;
import com.kafka.backend.supplementalwork.SupplementalWorkEntry;
import com.kafka.backend.supplementalwork.SupplementalWorkEntryService;
import com.kafka.backend.worktimeentry.WorkTimeEntry;
import com.kafka.backend.worktimeentry.WorkTimeEntryService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

@RestController
@RequestMapping("/api/work-records")
public class WorkRecordController {

    private final WorkRecordService service;
    private final WorkTimeEntryService workTimeEntryService;
    private final SupplementalWorkEntryService supplementalWorkEntryService;
    private final WorkRecordActuals actuals;

    public WorkRecordController(
            WorkRecordService service,
            WorkTimeEntryService workTimeEntryService,
            SupplementalWorkEntryService supplementalWorkEntryService,
            WorkRecordActuals actuals
    ) {
        this.service = service;
        this.workTimeEntryService = workTimeEntryService;
        this.supplementalWorkEntryService = supplementalWorkEntryService;
        this.actuals = actuals;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<WorkRecordResponse> list(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean includeCalendarActuals
    ) {
        List<WorkRecord> records = service.listInRange(from, to);
        List<UUID> recordIds = records.stream().map(WorkRecord::getId).toList();
        Map<UUID, List<WorkTimeEntry>> entriesByWorkRecordId = workTimeEntryService.findByWorkRecordIds(recordIds);
        Map<UUID, List<SupplementalWorkEntry>> supplementalEntriesByWorkRecordId =
                supplementalWorkEntryService.findByWorkRecordIds(recordIds);
        OffsetDateTime now = OffsetDateTime.now(AppTimeZone.ZONE);
        var standalone = includeCalendarActuals ? actuals.completedStandalone(from, to, now)
                : Map.<LocalDate, List<WorkRecordActuals.Actual>>of();
        var days = new TreeMap<LocalDate, WorkRecordResponse>();
        for (WorkRecord record : records) {
            LocalDate date = record.getWorkDate();
            days.put(date, WorkRecordResponse.from(record, date,
                    entriesByWorkRecordId.getOrDefault(record.getId(), List.of()),
                    supplementalEntriesByWorkRecordId.getOrDefault(record.getId(), List.of()),
                    standalone.getOrDefault(date, List.of()), now));
        }
        standalone.forEach((date, entries) -> days.computeIfAbsent(date,
                key -> WorkRecordResponse.from(null, key, List.of(), List.of(), entries, now)));
        return List.copyOf(days.values());
    }

    @GetMapping("/{date}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<WorkRecordResponse> detail(
            @PathVariable LocalDate date,
            @RequestParam(defaultValue = "false") boolean includeCalendarActuals
    ) {
        var record = service.find(date);
        var now = OffsetDateTime.now(AppTimeZone.ZONE);
        var standalone = includeCalendarActuals ? actuals.completedStandalone(date, date, now).getOrDefault(date, List.of())
                : List.<WorkRecordActuals.Actual>of();
        if (record.isEmpty() && standalone.isEmpty()) return ResponseEntity.noContent().build();
        var entries = record.map(row -> workTimeEntryService.findByWorkRecord(row.getId())).orElseGet(List::of);
        var supplemental = record.map(row -> supplementalWorkEntryService.findByWorkRecord(row.getId())).orElseGet(List::of);
        return ResponseEntity.ok(WorkRecordResponse.from(record.orElse(null), date, entries, supplemental, standalone, now));
    }

    @PutMapping("/{date}")
    public WorkRecordResponse upsert(@PathVariable LocalDate date, @RequestBody WorkRecordRequest request) {
        WorkRecord saved = service.upsert(date, request);
        return WorkRecordResponse.from(
                saved,
                workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId())
        );
    }

    public record ScoreInput(Integer score, Integer expectedVersion) {}

    @PutMapping("/{date}/score")
    public WorkRecordResponse score(@PathVariable LocalDate date, @RequestBody tools.jackson.databind.JsonNode body) {
        if (body == null || !body.isObject() || !body.has("score") || !body.has("expectedVersion")
                || !body.get("expectedVersion").isIntegralNumber() || !body.get("expectedVersion").canConvertToInt()
                || (!body.get("score").isNull() && (!body.get("score").isIntegralNumber() || !body.get("score").canConvertToInt())))
            throw new com.kafka.backend.common.InvalidRequestException("업무 점수와 버전은 정수로 입력하세요.");
        ScoreInput input = new ScoreInput(body.get("score").isNull() ? null : body.get("score").intValue(), body.get("expectedVersion").intValue());
        WorkRecord saved = service.updateScore(date, input.score(), input.expectedVersion());
        return WorkRecordResponse.from(saved, workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId()));
    }

    @PostMapping("/{date}/clock-in")
    public WorkRecordResponse clockIn(@PathVariable LocalDate date, @RequestBody WorkRecordActionRequest request) {
        WorkRecord saved = service.clockIn(date, request);
        return WorkRecordResponse.from(
                saved,
                workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId())
        );
    }

    @PostMapping("/{date}/clock-out")
    public WorkRecordResponse clockOut(@PathVariable LocalDate date, @RequestBody WorkRecordActionRequest request) {
        WorkRecord saved = service.clockOut(date, request);
        return WorkRecordResponse.from(
                saved,
                workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId())
        );
    }

    @PostMapping("/{date}/clock-times/clear")
    public WorkRecordResponse clearClockTimes(@PathVariable LocalDate date, @RequestBody WorkRecordActionRequest request) {
        WorkRecord saved = service.clearClockTimes(date, request);
        return WorkRecordResponse.from(
                saved,
                workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId())
        );
    }

    /** 결근 정정 (absence correction) — only eligible on a record whose
     *  current status is ABSENT. See WorkRecordService.correctAbsence. */
    @PostMapping("/{date}/absence-correction")
    public WorkRecordResponse correctAbsence(@PathVariable LocalDate date, @RequestBody WorkRecordRequest request) {
        WorkRecord saved = service.correctAbsence(date, request);
        return WorkRecordResponse.from(
                saved,
                workTimeEntryService.findByWorkRecord(saved.getId()),
                supplementalWorkEntryService.findByWorkRecord(saved.getId())
        );
    }
}
