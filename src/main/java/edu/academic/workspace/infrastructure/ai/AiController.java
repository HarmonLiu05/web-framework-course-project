package edu.academic.workspace.infrastructure.ai;

import edu.academic.workspace.identity.AcademicUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AiController {
    record KnowledgeAvailability(AiGateway.Availability embedding, AiGateway.AnswerAvailability answer) {}
    private final AiGateway ai;

    AiController(AiGateway ai) {
        this.ai = ai;
    }

    @GetMapping("/api/ai")
    AiGateway.Availability availability(@AuthenticationPrincipal AcademicUser user) {
        return ai.availability(user.id());
    }

    @GetMapping("/api/ai/knowledge")
    ResponseEntity<KnowledgeAvailability> knowledge(@AuthenticationPrincipal AcademicUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new KnowledgeAvailability(ai.embeddingAvailability(), ai.answerAvailability(user.id())));
    }
}
