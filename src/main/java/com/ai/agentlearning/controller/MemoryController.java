package com.ai.agentlearning.controller;

import com.ai.agentlearning.memory.MemoryStore;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {
    private final MemoryStore memory;
    @GetMapping
    public Map<String,Object> view(@RequestAttribute("subject") String user,
            @RequestParam(defaultValue="9223372036854775807") long before) {
        if (!user.startsWith("ltm-")) return Map.of("available",false);
        return memory.view(user,before);
    }
    @PostMapping
    public Map<String,Object> change(@RequestAttribute("subject") String user,@RequestBody MemoryStore.Change cmd) {
        memory.change(user,cmd);
        return memory.view(user,Long.MAX_VALUE);
    }
}
