package com.ecommerce.service.v2;
import com.ecommerce.dto.v2.RecommendationDtos;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
@Service
@RequiredArgsConstructor
@Transactional
public class RecommendationFactsService {
    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final ProductRepository products;
    @Value("${agent.recommendation.data-domain:DISABLED}") private String domain;
    @Value("${agent.recommendation.legacy-order-zone:Asia/Shanghai}") private String orderZone;
    @jakarta.annotation.PostConstruct
    public void validateDomain(){
        if(!java.util.Set.of("DISABLED","DEMO","VERIFIED_LOCAL").contains(domain))throw new IllegalStateException("不支持的推荐数据域");
        if("DEMO".equals(domain)) requireDemo();
    }
    public String domain(){return domain;}
    public Map<String,Object> release(Long admin,Long product,RecommendationDtos.ReleaseRequest r) {
        V2Users.requireAdmin(users,admin);
        products.findByIdForUpdate(product).orElseThrow(()->V2ApiException.notFound("商品不存在"));
        var existing=jdbc.queryForList("SELECT * FROM om_product_release_facts WHERE product_id=? FOR UPDATE",product);
        long version=existing.isEmpty()?0:((Number)existing.get(0).get("version")).longValue();
        if(version!=r.expectedVersion())throw V2ApiException.conflict("VERSION_CONFLICT","上市资料已变化");
        if(r.releaseDate()!=null) {
            if(r.releaseDate().isAfter(LocalDate.now(ZoneOffset.UTC)) || r.sourceKind()==null || r.sourceRef()==null || r.sourceRef().isBlank())
                throw V2ApiException.invalidArgument("需要可核实的上市日期与来源，不能使用未来日期");
            if("DEMO".equals(r.sourceKind())) requireDemo();
        } else if(r.sourceKind()!=null || r.sourceRef()!=null) throw V2ApiException.invalidArgument("清除资料时来源也应为空");
        jdbc.update("INSERT INTO om_product_release_facts(product_id,version,release_date,source_kind,source_ref,verified_at) VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE version=VALUES(version),release_date=VALUES(release_date),source_kind=VALUES(source_kind),source_ref=VALUES(source_ref),verified_at=VALUES(verified_at)",
            product,version+1,r.releaseDate(),r.sourceKind(),r.sourceRef(),r.releaseDate()==null?null:LocalDateTime.now(ZoneOffset.UTC));
        return jdbc.queryForMap("SELECT * FROM om_product_release_facts WHERE product_id=?",product);
    }
    public Map<String,Object> refresh(Long admin){V2Users.requireAdmin(users,admin);return refreshSystem();}
    public Map<String,Object> refreshSystem() {
        requireDemo();
        jdbc.queryForList("SELECT id FROM om_metric_refresh_lock WHERE id=1 FOR UPDATE");
        Instant asOf=Instant.now().truncatedTo(ChronoUnit.HOURS),start=asOf.minus(30,ChronoUnit.DAYS);
        String key="DEMO:"+asOf;
        var old=jdbc.queryForList("SELECT * FROM om_sales_metric_runs WHERE refresh_key=? AND status='COMPLETE' FOR UPDATE",key);
        if(!old.isEmpty())return old.get(0);
        String id=UUID.randomUUID().toString();
        LocalDateTime endUtc=LocalDateTime.ofInstant(asOf,ZoneOffset.UTC),startUtc=LocalDateTime.ofInstant(start,ZoneOffset.UTC);
        jdbc.update("INSERT INTO om_sales_metric_runs(id,refresh_key,data_kind,status,window_start,window_end,as_of) VALUES(?,?,'DEMO','BUILDING',?,?,?)",id,key,startUtc,endUtc,endUtc);
        // 一条一致性读查询同时取得订单状态和订单项，不使用 sold_count。
        var counts=jdbc.queryForList("SELECT oi.product_id,SUM(oi.quantity) units FROM order_items oi JOIN orders o ON o.id=oi.order_id WHERE o.payment_status=1 AND o.status IN(1,2,3) AND o.paid_at>=? AND o.paid_at<? GROUP BY oi.product_id",
            LocalDateTime.ofInstant(start,ZoneId.of(orderZone)).toString(),LocalDateTime.ofInstant(asOf,ZoneId.of(orderZone)).toString());
        for(var c:counts)jdbc.update("INSERT INTO om_sales_metric_items(metric_run_id,product_id,units_30d) VALUES(?,?,?)",id,c.get("product_id"),c.get("units"));
        jdbc.update("UPDATE om_sales_metric_runs SET status='COMPLETE',completed_at=? WHERE id=?",LocalDateTime.now(ZoneOffset.UTC),id);
        jdbc.update("DELETE FROM om_sales_metric_runs WHERE as_of<?",LocalDateTime.ofInstant(asOf.minus(7,ChronoUnit.DAYS),ZoneOffset.UTC));
        return jdbc.queryForMap("SELECT * FROM om_sales_metric_runs WHERE id=?",id);
    }
    private void requireDemo() {
        String database=jdbc.queryForObject("SELECT DATABASE()",String.class);
        if(!"DEMO".equals(domain) || database==null || !(database.startsWith("ordermate_check_") || database.startsWith("ordermate_demo_")))
            throw V2ApiException.conflict("STRATEGY_UNAVAILABLE","DEMO 统计仅允许独立演示或测试库");
    }
}
