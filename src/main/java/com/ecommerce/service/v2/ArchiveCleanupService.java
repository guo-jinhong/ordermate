package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.OmConversationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 归档会话的物理清理：只处理已归档、超过保留期且没有有效 run 的会话。
 *
 * 多候选引入后单靠外键级联不够：方案与槽位互指、任务又指向两者，级联顺序不确定，
 * 删除任务行会撞 fk_om_plan_option / fk_om_task_selected_option。因此先解除任务、方案上的
 * 指针，再按计划失效状态关闭待确认，最后自上而下删除任务子树，订单与稳定购买意图保留。
 * 已确认的交互卡片靠 confirmationId 恢复，删除前先把闭确认的关键字段写进日志。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ArchiveCleanupService {

    private final OmConversationRepository conversations;
    private final AgentProperties properties;
    private final JdbcTemplate jdbc;

    /** 按当前配置执行一轮清理，返回实际删除的会话数。 */
    @Transactional
    public int purgeExpiredArchives() {
        AgentProperties.ArchiveCleanup cleanup = properties.getArchiveCleanup();
        return purgeExpiredArchives(V2Validation.now(), properties.getArchiveRetentionDays(),
                cleanup.getBatchSize());
    }

    /** 显式参数版本，供维护任务和真实数据库测试使用。 */
    @Transactional
    public int purgeExpiredArchives(Instant now, int retentionDays, int batchSize) {
        if (retentionDays < 0) {
            throw V2ApiException.invalidArgument("保留天数不能为负");
        }
        if (batchSize < 1) {
            throw V2ApiException.invalidArgument("批量大小必须为正整数");
        }
        Instant cutoff = now.minus(Duration.ofDays(retentionDays));
        List<String> ids = conversations.findPurgeableIds(cutoff, PageRequest.of(0, batchSize));
        if (ids.isEmpty()) {
            return 0;
        }
        for (String conversationId : ids) {
            purgeConversationTasks(conversationId, now);
        }
        int deleted = conversations.deleteByIds(ids);
        log.info("Archived conversation purge: candidates={}, deleted={}, retentionDays={}",
                ids.size(), deleted, retentionDays);
        return deleted;
    }

    /** 先清理该会话下所有任务的多候选关联，再删除任务行本身。 */
    private void purgeConversationTasks(String conversationId, Instant now) {
        List<String> taskIds = jdbc.queryForList(
                "SELECT id FROM om_selection_tasks WHERE conversation_id = ?", String.class, conversationId);
        if (taskIds.isEmpty()) {
            return;
        }
        List<Object[]> closing = jdbc.query(
                "SELECT id, task_id, plan_id, option_id, token FROM om_purchase_confirmations "
                        + "WHERE task_id IN (SELECT id FROM om_selection_tasks WHERE conversation_id = ?) "
                        + "AND status = 'PENDING' ORDER BY id ASC",
                (rs, rowNum) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5)}, conversationId);
        for (Object[] row : closing) {
            log.info("Archive purge closing pending confirmation: id={}, task={}, plan={}, option={}, "
                            + "token(sha)={}", row[0], row[1], row[2], row[3], fingerprint((String) row[4]));
        }
        jdbc.update("UPDATE om_purchase_confirmations SET status = 'INVALIDATED', "
                + "decided_at = ?, error_code = 'ARCHIVED' "
                + "WHERE task_id IN (SELECT id FROM om_selection_tasks WHERE conversation_id = ?) "
                + "AND status = 'PENDING'", now, conversationId);
        for (String taskId : taskIds) {
            // 先断开任务与方案上的指针，避免删除槽位时撞多列外键。
            jdbc.update("UPDATE om_selection_tasks SET option_group_id = NULL, selected_option_id = NULL, "
                    + "current_plan_id = NULL, active_confirmation_id = NULL WHERE id = ?", taskId);
            jdbc.update("UPDATE om_selection_plans SET option_id = NULL, option_revision = NULL "
                    + "WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_purchase_confirmations WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_plan_options WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_option_groups WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_task_mutations WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_selection_plan_items WHERE plan_id IN "
                    + "(SELECT id FROM om_selection_plans WHERE task_id = ?)", taskId);
            jdbc.update("DELETE FROM om_selection_plans WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM om_selection_tasks WHERE id = ?", taskId);
        }
    }

    /** token 只留不可逆短指纹，日志里不出现明文。 */
    private String fingerprint(String token) {
        if (token == null) {
            return null;
        }
        String hash = Integer.toHexString(token.hashCode());
        return hash.length() >= 8 ? hash.substring(0, 8) : UUID.nameUUIDFromBytes(token.getBytes()).toString()
                .substring(0, 8);
    }
}
