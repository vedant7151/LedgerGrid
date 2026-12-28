package com.payflow.transactions.web;

import com.payflow.transactions.domain.CompensationEntry;
import com.payflow.transactions.domain.CompensationStatus;
import com.payflow.transactions.repository.CompensationEntryRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin-only visibility into refunds that exhausted retries and require manual action. */
@RestController
@RequestMapping("/transactions/compensations")
@Tag(name = "Compensations", description = "Admin inspection of failed refund compensations")
public class CompensationAdminController {

    private final CompensationEntryRepository queue;

    public CompensationAdminController(CompensationEntryRepository queue) {
        this.queue = queue;
    }

    @Operation(summary = "List permanently failed compensation entries (ADMIN only)")
    @GetMapping("/failed")
    public List<CompensationEntry> failed() {
        return queue.findByStatusOrderByLastAttemptedAtAsc(CompensationStatus.FAILED_PERMANENTLY);
    }
}
