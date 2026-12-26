package com.ecommerce.scheduler;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.service.v2.ArchiveCleanupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 归档会话 30 天物理清理调度器。
 * 分批删除并在单轮内限制批次数，避免长事务；单批失败只记录日志，下一轮继续。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ArchiveCleanupScheduler {

    private final ArchiveCleanupService cleanupService;
    private final AgentProperties properties;

    @Scheduled(fixedDelayString = "${agent.archive-cleanup.fixed-delay-ms:86400000}")
    public void purgeArchivedConversations() {
        int batches = Math.max(1, properties.getArchiveCleanup().getMaxBatchesPerRun());
        int total = 0;
        try {
            for (int i = 0; i < batches; i++) {
                int deleted = cleanupService.purgeExpiredArchives();
                total += deleted;
                if (deleted == 0) {
                    break;
                }
            }
        } catch (Exception ex) {
            log.error("Archived conversation purge failed after {} rows", total, ex);
            return;
        }
        if (total > 0) {
            log.info("Archived conversation purge finished: deleted={}", total);
        }
    }
}
