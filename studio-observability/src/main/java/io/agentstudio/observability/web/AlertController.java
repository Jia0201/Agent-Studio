package io.agentstudio.observability.web;

import io.agentstudio.observability.service.AlertService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/alerts")
public class AlertController {
    private final AlertService alertService;

    public AlertController(AlertService alertService) {
        this.alertService = alertService;
    }

    @GetMapping("/rules")
    public Map<String, Object> listRules() {
        return alertService.listRules();
    }

    @PutMapping("/rules/{kind}")
    public Map<String, Object> saveRule(
            @PathVariable("kind") String kind,
            @RequestBody Map<String, Object> body) {
        if (!(body.get("expected_version") instanceof Integer expectedInt)
                || expectedInt < 0 || expectedInt >= Integer.MAX_VALUE
                || !(body.get("enabled") instanceof Boolean enabled)
                || !(body.get("min_severity") instanceof String minSeverity)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REQUEST");
        }
        return alertService.saveRule(kind, expectedInt, enabled, minSeverity);
    }

    @GetMapping("")
    public Map<String, Object> listAlerts(
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "before_id", required = false) Long beforeId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "kind", required = false) String kind) {
        return alertService.listAlerts(limit, beforeId, status, kind);
    }

    @PutMapping("/{alertId}/status")
    public Map<String, Object> updateAlertStatus(
            @PathVariable("alertId") String alertId,
            @RequestBody Map<String, Object> body) {
        if (!alertId.matches("^[1-9][0-9]{0,18}$") || !(body.get("status") instanceof String status)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REQUEST");
        }
        return alertService.changeAlertStatus(Long.parseLong(alertId), status);
    }

    @GetMapping("/notifications")
    public Map<String, Object> listNotifications(
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "before_id", required = false) Long beforeId,
            @RequestParam(name = "status", required = false) String status) {
        return alertService.listNotifications(limit, beforeId, status);
    }

    @GetMapping("/history")
    public Map<String, Object> listHistory(
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "before_id", required = false) Long beforeId,
            @RequestParam(name = "alert_id", required = false) Long alertId,
            @RequestParam(name = "kind", required = false) String kind) {
        return alertService.listHistory(limit, beforeId, alertId, kind);
    }
}
