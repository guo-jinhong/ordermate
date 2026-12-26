package com.ecommerce.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * v2 Agent 通道的配置基线。默认值与第一层设计一致，可通过环境变量覆盖。
 * 服务凭证本身不在此处打印或序列化，只在鉴权时参与恒定时间比较。
 */
@Component
@ConfigurationProperties(prefix = "agent")
@Getter
@Setter
public class AgentProperties {

    /** 服务凭证，来自 AGENT_SERVICE_TOKEN；空或不足 minTokenBytes 时 v2 接口按未就绪处理。 */
    private String serviceToken = "";

    /** 服务凭证最小字节数，设计基线为 32。 */
    private int minTokenBytes = 32;

    /** 生成租期秒数，默认 90 秒。 */
    private int runLeaseSeconds = 90;

    /** 确认有效期秒数，默认 180 秒。 */
    private int confirmationTtlSeconds = 180;

    /** 归档会话物理保留天数，默认 30 天。 */
    private int archiveRetentionDays = 30;

    private Limits limits = new Limits();

    private ArchiveCleanup archiveCleanup = new ArchiveCleanup();

    @Getter
    @Setter
    public static class ArchiveCleanup {
        /** 单批删除的会话数，避免长事务。 */
        private int batchSize = 100;
        /** 单轮最多处理批次数，防止无限循环。 */
        private int maxBatchesPerRun = 10;
        /** 调度间隔（毫秒），默认一天。 */
        private long fixedDelayMs = 86_400_000L;
    }

    @Getter
    @Setter
    public static class Limits {
        /** 单账号最多 ACTIVE 会话数。 */
        private int maxActiveConversationsPerUser = 200;
        /** 单会话最多消息条数（含用户消息与助手占位）。 */
        private int maxMessagesPerConversation = 10000;
        /** 用户文本上限。 */
        private int maxUserTextLength = 4000;
        /** 助手文本上限。 */
        private int maxAssistantTextLength = 12000;
        /** 摘要文本上限。 */
        private int maxSummaryLength = 12000;
        /** cardPayload 字节上限（64 KiB）。 */
        private int maxCardPayloadBytes = 65536;
        /** 请求体字节上限（256 KiB）。 */
        private int maxRequestBytes = 262144;
        /** 分页默认与上限，消息与列表共用。 */
        private int defaultPageSize = 50;
        private int maxPageSize = 100;
    }
}
