package io.agentweave.benchmark;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/v1/runs")
public class RunController {

    private final BenchmarkService benchmarkService;

    public RunController(BenchmarkService benchmarkService) {
        this.benchmarkService = benchmarkService;
    }

    @PostMapping
    public ResponseEntity<BenchmarkService.CreateRunResp> createRun(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @RequestHeader("Idempotency-Key") String idemKey,
            @RequestBody BenchmarkService.CreateRunReq req
    ) {
        var resp = benchmarkService.createRun(ownerId, idemKey, req);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(resp);
    }

    @GetMapping("/{id}")
    public BenchmarkService.RunStatusResp getRun(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long runId
    ) {
        return benchmarkService.getRunStatus(ownerId, runId);
    }

    @GetMapping("/{id}/tasks")
    public java.util.List<BenchmarkService.RunTaskItem> listRunTasks(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long runId
    ) {
        return benchmarkService.listRunTasks(ownerId, runId);
    }

    @PostMapping("/{id}/pause")
    public java.util.Map<String, Object> pauseRun(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long runId) {
        return benchmarkService.controlRun(ownerId, runId, "PAUSE");
    }

    @PostMapping("/{id}/resume")
    public java.util.Map<String, Object> resumeRun(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long runId) {
        return benchmarkService.controlRun(ownerId, runId, "RESUME");
    }

    @PostMapping("/{id}/cancel")
    public java.util.Map<String, Object> cancelRun(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long runId) {
        return benchmarkService.controlRun(ownerId, runId, "CANCEL");
    }
}