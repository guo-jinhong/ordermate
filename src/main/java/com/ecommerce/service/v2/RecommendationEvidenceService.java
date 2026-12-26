package com.ecommerce.service.v2;
import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.entity.*;
import com.ecommerce.exception.V2ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.*;
import java.util.*;
@Service
@RequiredArgsConstructor
public class RecommendationEvidenceService {
    private final JdbcTemplate jdbc;
    private final RecommendationFactsService facts;
    Map<String,Object> evidence(OptionStrategy strategy,List<Long> products,OptionDtos.EvidenceContext context) {
        if(context!=null && context.searchReport()!=null && SelectionCanonical.toJson(context.searchReport()).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>8192)
            throw V2ApiException.invalidArgument("searchReport 超出 8 KiB 上限");
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("strategy",strategy.name());result.put("checkedAt",Instant.now().toString());result.put("amountBasis","PRODUCT_SUBTOTAL");
        if(strategy==OptionStrategy.BUDGET) {
            if(context!=null && (context.metricRunId()!=null || context.releaseFactVersions()!=null && !context.releaseFactVersions().isEmpty())) throw V2ApiException.invalidArgument("BUDGET 不接受排名事实");
        } else if(strategy==OptionStrategy.NEWEST) {
            if("DISABLED".equals(facts.domain()))throw unavailable("DISABLED");
            Map<Long,Long> versions=new HashMap<>();
            if(context!=null && context.releaseFactVersions()!=null)for(var f:context.releaseFactVersions())
                if(versions.put(f.productId(),f.version())!=null)throw V2ApiException.invalidArgument("上市资料版本重复");
            List<Map<String,Object>> evidence=new ArrayList<>();
            for(Long product:products) {
                var rows=jdbc.queryForList("SELECT * FROM om_product_release_facts WHERE product_id=? FOR SHARE",product);
                if(rows.isEmpty() || rows.get(0).get("release_date")==null)throw stale();
                var row=rows.get(0);
                if(!Objects.equals(versions.get(product),((Number)row.get("version")).longValue()))throw stale();
                if("DEMO".equals(row.get("source_kind")) && !"DEMO".equals(facts.domain()))throw unavailable("DEMO_SOURCE");
                Map<String,Object> fact=new LinkedHashMap<>();fact.put("productId",product);fact.put("releaseDate",row.get("release_date").toString());
                fact.put("version",row.get("version"));fact.put("sourceKind",row.get("source_kind"));fact.put("sourceRef",row.get("source_ref"));
                fact.put("reviewStale",time(row.get("verified_at")).isBefore(Instant.now().minus(Duration.ofDays(180))));evidence.add(fact);
            } result.put("releaseFacts",evidence);
        } else if(strategy==OptionStrategy.POPULAR) {
            var metric=metric(context==null?null:context.metricRunId());
            long sum=0;List<Map<String,Object>> counts=new ArrayList<>();
            for(Long product:products){long units=units(metric.get("id").toString(),product);sum+=units;counts.add(Map.of("productId",product,"units30d",units));}
            if(sum==0)throw unavailable("NO_SALES_SAMPLE");
            result.put("metricRunId",metric.get("id"));result.put("dataKind","DEMO");
            result.put("windowStart",time(metric.get("window_start")).toString());result.put("windowEnd",time(metric.get("window_end")).toString());
            result.put("asOf",time(metric.get("as_of")).toString());result.put("items",counts);
        } else throw unavailable("LEGACY");
        if(context!=null && context.searchReport()!=null)result.put("reported",context.searchReport());
        return result;
    }
    Map<String,Object> metric(String id) {
        if(!"DEMO".equals(facts.domain()))throw unavailable("UNVERIFIED_SALES_SOURCE");
        List<Map<String,Object>> rows=id==null?jdbc.queryForList("SELECT * FROM om_sales_metric_runs WHERE data_kind='DEMO' AND status='COMPLETE' ORDER BY as_of DESC,id DESC LIMIT 1"):
            jdbc.queryForList("SELECT * FROM om_sales_metric_runs WHERE id=? AND data_kind='DEMO' AND status='COMPLETE'",id);
        if(rows.isEmpty() || time(rows.get(0).get("as_of")).isBefore(Instant.now().minus(Duration.ofHours(6)))) { if(id==null)throw unavailable("STALE_METRIC");throw stale(); }
        return rows.get(0);
    }
    long units(String run,Long product){var n=jdbc.queryForObject("SELECT COALESCE(MAX(units_30d),0) FROM om_sales_metric_items WHERE metric_run_id=? AND product_id=?",Long.class,run,product);return n==null?0:n;}
    static Instant time(Object o){return o instanceof java.sql.Timestamp t?t.toLocalDateTime().toInstant(ZoneOffset.UTC):((LocalDateTime)o).toInstant(ZoneOffset.UTC);}
    static V2ApiException unavailable(String reason){return new V2ApiException(409,"STRATEGY_UNAVAILABLE",false,"该推荐策略暂不可用",Map.of("reason",reason));}
    static V2ApiException stale(){return V2ApiException.conflict("EVIDENCE_STALE","推荐依据不存在、已更新或已过期");}
}
