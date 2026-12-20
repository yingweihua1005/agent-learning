package com.ai.agentlearning.controller;

import com.ai.agentlearning.observability.DiagnosticQuery;
import com.ai.agentlearning.observability.DiagnosticSettings;
import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/diagnostics")
@RequiredArgsConstructor
public class DiagnosticController {
    private final DiagnosticQuery query;
    private final DiagnosticSettings settings;

    @ModelAttribute
    void noCache(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/access")
    public Map<String,Boolean> access(@RequestAttribute("subject") String user) {
        return Map.of("enabled",settings.allows(user));
    }

    @GetMapping("/overview")
    public Map<String,Object> overview(@RequestAttribute("subject") String user,
                                       @RequestParam(defaultValue="24") int hours) {
        return query.overview(user,hours);
    }

    @GetMapping("/recent")
    public DiagnosticQuery.Page recent(@RequestAttribute("subject") String user,
            @RequestParam(defaultValue="24") int hours, @RequestParam(required=false) String status,
            @RequestParam(required=false) String agent, @RequestParam(required=false) UUID sessionId,
            @RequestParam(required=false) Long before, @RequestParam(defaultValue="20") int limit) {
        return query.recent(user,hours,status,agent,sessionId,before,limit);
    }

    @GetMapping("/turns/{turn}")
    public List<Map<String,Object>> attempts(@RequestAttribute("subject") String user, @PathVariable UUID turn) {
        return query.attempts(user,turn);
    }

    @GetMapping("/executions/{id}")
    public Map<String,Object> execution(@RequestAttribute("subject") String user, @PathVariable UUID id)
            throws JsonProcessingException {
        return query.execution(user,id);
    }
}
