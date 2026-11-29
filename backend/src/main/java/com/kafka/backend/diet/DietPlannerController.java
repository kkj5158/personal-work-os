package com.kafka.backend.diet;

import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/diet/planner/goals")
public class DietPlannerController {
    private final DietPlannerService planner;

    public DietPlannerController(DietPlannerService planner) {
        this.planner = planner;
    }

    @GetMapping
    public List<DietPlannerService.Goal> list(@RequestParam(required = false) LocalDate from,
                                               @RequestParam(required = false) LocalDate to) {
        return planner.list(from, to);
    }

    @PutMapping("/{id}")
    public DietPlannerService.Goal save(@PathVariable String id, @RequestBody DietPlannerService.Draft draft) {
        return planner.save(id, draft);
    }

    @PostMapping("/{id}/archive")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void archive(@PathVariable String id, @RequestBody Archive request) {
        planner.archive(id, request.revision());
    }

    public record Archive(long revision) {}
}
