package com.ecommerce.scheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import com.ecommerce.service.v2.RecommendationFactsService;
@Component
@RequiredArgsConstructor
@Slf4j
public class RecommendationMetricScheduler {
    private final RecommendationFactsService facts;
    @Scheduled(cron="${agent.recommendation.metric-refresh-cron:0 0 * * * *}",zone="UTC")
    public void refresh(){if(!"DEMO".equals(facts.domain()))return;try{facts.refreshSystem();}catch(Exception e){log.warn("演示销量统计刷新失败，保留上一完整快照",e);}}
}
