package com.platform.bpm.app.web;

import com.platform.bpm.core.dispatch.OutboundDispatchModels.RegisterWebhookRequest;
import com.platform.bpm.core.dispatch.OutboundDispatchService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/webhooks")
public class DispatchController {

    private final OutboundDispatchService dispatchService;

    public DispatchController(OutboundDispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @PostMapping("/subscriptions")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> registerSubscription(@RequestBody RegisterWebhookRequest req) {
        UUID id = dispatchService.registerWebhookSubscription(req);
        return Map.of("id", id, "subscriptionKey", req.subscriptionKey());
    }

    @GetMapping("/dead")
    public List<Map<String, Object>> listDead(@RequestParam(defaultValue = "50") int limit) {
        return dispatchService.listDeadDispatches(limit);
    }

    @PostMapping("/dead/{dispatchId}/replay")
    public Map<String, Object> replayDead(@PathVariable long dispatchId) {
        int updated = dispatchService.replayDeadDispatch(dispatchId);
        return Map.of("dispatchId", dispatchId, "requeued", updated > 0);
    }
}
