package edu.academic.workspace.infrastructure.ai;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AiController {
    private final AiGateway ai;

    AiController(AiGateway ai) {
        this.ai = ai;
    }

    @GetMapping("/api/ai")
    AiGateway.Availability availability() {
        return ai.availability();
    }
}
