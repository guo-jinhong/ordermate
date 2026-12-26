package com.ecommerce.service.v2;
import com.ecommerce.dto.v2.*;
import com.ecommerce.entity.*;
import com.ecommerce.repository.*;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.config.AgentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.*;
import java.util.*;
import java.math.BigDecimal;
import java.time.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
@Service
@RequiredArgsConstructor
@Transactional(readOnly=true)
public class RecommendationSearchService {
    private final JdbcTemplate jdbc;
    private final OmSelectionTaskRepository tasks;
    private final OmPlanOptionRepository options;
    private final RecommendationEvidenceService evidence;
    private final RecommendationFactsService facts;
    private final AgentProperties properties;
    private final ObjectMapper json;

    public Map<String,Object> search(Long user,String taskId,RecommendationDtos.SearchRequest r) {
        var task=tasks.findOwned(V2Validation.requireUuid(taskId,"taskId"),user).orElseThrow(()->V2ApiException.notFound("任务不存在"));
        OptionInvariants.requireRequirementsVersion(task,r.requirementsVersion());
        var model=SelectionRequirements.parse(task.getRequirements());var requirement=model.item(r.requirementId());
        if(!model.isComplete())throw V2ApiException.conflict("TASK_NEEDS_INPUT","请先补齐需求");
        if(r.strategy()==OptionStrategy.LEGACY)throw RecommendationEvidenceService.unavailable("LEGACY");
        int quantity=requirement.quantity(),limit=r.limit()==null?12:r.limit();
        Map<String,Integer> base=Map.of();Map<String,Object> history=Map.of();
        if(r.optionId()!=null || r.kind()!=null || r.basePlanId()!=null || r.expectedOptionRevision()!=null || r.target()!=null || Boolean.TRUE.equals(r.replaceAllProducts())) {
            if(r.optionId()==null || r.kind()==null || r.basePlanId()==null || r.expectedOptionRevision()==null)throw V2ApiException.invalidArgument("换荐查询缺少槽位、基准或版本");
            var option=options.findByIdAndTaskId(V2Validation.requireUuid(r.optionId(),"optionId"),task.getId()).orElseThrow(()->V2ApiException.notFound("候选不存在"));
            OptionInvariants.requireOptionRevision(option,r.expectedOptionRevision());
            if(!Objects.equals(task.getOptionGroupId(),option.getGroupId()) || !r.basePlanId().equals(option.getCurrentPlanId()))throw V2ApiException.conflict("OPTION_VERSION_CONFLICT","基准方案已变化");
            if(option.getStrategy()!=OptionStrategy.LEGACY && option.getStrategy()!=r.strategy())throw V2ApiException.invalidArgument("查询策略与槽位不一致");
            history=ReplacementPublicationService.copy(option.getExclusionState());
            var rows=jdbc.queryForList("SELECT product_id,requirement_allocations FROM om_selection_plan_items WHERE plan_id=?",r.basePlanId());
            base=new TreeMap<>();
            for(var row:rows)for(var a:allocations(row.get("requirement_allocations")))base.put(a.get("requirementId")+":"+row.get("product_id"),((Number)a.get("quantity")).intValue());
            if(r.kind()==OptionDtos.ReplacementKind.ITEM){
                if(r.target()==null || Boolean.TRUE.equals(r.replaceAllProducts()) || !r.requirementId().equals(r.target().requirementId()))throw V2ApiException.invalidArgument("单项目标不正确");
                Integer target=base.get(r.requirementId()+":"+r.target().productId());if(target==null)throw V2ApiException.invalidArgument("目标分配不存在");quantity=target;
            } else if(r.target()!=null)throw V2ApiException.invalidArgument("整套查询不能指定单项目标");
        }
        Map<String,Object> binding=new LinkedHashMap<>();binding.put("user",user);binding.put("task",task.getId());binding.put("reqVersion",r.requirementsVersion());
        binding.put("strategy",r.strategy());binding.put("requirement",r.requirementId());binding.put("option",r.optionId());binding.put("revision",r.expectedOptionRevision());
        binding.put("base",r.basePlanId());binding.put("kind",r.kind());binding.put("target",r.target());binding.put("all",r.replaceAllProducts());binding.put("limit",limit);binding.put("domain",facts.domain());
        String hash=SelectionCanonical.multiHash(binding);Map<String,Object> cursor=r.after()==null?Map.of():decode(r.after(),hash);
        String metric=null;Map<String,Object> metricSnapshot=Map.of();
        if(r.strategy()==OptionStrategy.POPULAR){metricSnapshot=evidence.metric(cursor.get("metric")==null?null:cursor.get("metric").toString());metric=metricSnapshot.get("id").toString();}
        if(r.strategy()==OptionStrategy.NEWEST && "DISABLED".equals(facts.domain()))throw RecommendationEvidenceService.unavailable("DISABLED");
        String rank=r.strategy()==OptionStrategy.NEWEST?"f.release_date":r.strategy()==OptionStrategy.POPULAR?"COALESCE(m.units_30d,0)":"p.price";
        boolean desc=r.strategy()!=OptionStrategy.BUDGET;
        String joins=" FROM products p JOIN categories c ON c.id=p.category_id";
        List<Object> args=new ArrayList<>();
        if(r.strategy()==OptionStrategy.NEWEST)joins+=" JOIN om_product_release_facts f ON f.product_id=p.id AND f.release_date IS NOT NULL";
        if(metric!=null){joins+=" LEFT JOIN om_sales_metric_items m ON m.product_id=p.id AND m.metric_run_id=?";args.add(metric);}
        String where=" WHERE p.status=1 AND c.status=1 AND p.category_id=? AND p.stock>=? AND JSON_UNQUOTE(JSON_EXTRACT(p.attributes,'$.product_type'))=?";
        args.add(requirement.categoryId());args.add(quantity);args.add(requirement.productType());
        if(r.strategy()==OptionStrategy.NEWEST && !"DEMO".equals(facts.domain()))where+=" AND f.source_kind<>'DEMO'";
        if(requirement.query()!=null && !requirement.query().isBlank()){where+=" AND p.name LIKE ?";args.add("%"+requirement.query().replace("%","\\%").replace("_","\\_")+"%");}
        if(!cursor.isEmpty()){
            where+=" AND ("+rank+(desc?" < ?":" > ?")+" OR ("+rank+"=? AND (p.price>? OR (p.price=? AND p.id>?))))";
            args.add(cursor.get("rank"));args.add(cursor.get("rank"));args.add(cursor.get("price"));args.add(cursor.get("price"));args.add(cursor.get("id"));
        }
        String sql="SELECT p.*,c.attribute_schema,c.attribute_schema_version,"+rank+" ranking_value"+joins+where+" ORDER BY "+rank+(desc?" DESC":" ASC")+",p.price ASC,p.id ASC LIMIT 501";
        Map<Long,Map<String,Object>> retainedProducts=new HashMap<>();
        if(r.kind()==OptionDtos.ReplacementKind.ITEM)for(String cell:base.keySet()){
            Long id=Long.valueOf(cell.substring(cell.lastIndexOf(':')+1));
            if(!retainedProducts.containsKey(id)){
                var existing=jdbc.queryForList("SELECT p.*,c.attribute_schema,c.attribute_schema_version,c.status category_status FROM products p JOIN categories c ON c.id=p.category_id WHERE p.id=?",id);
                if(existing.isEmpty())return empty("RETAINED_PRODUCT_UNAVAILABLE");
                retainedProducts.put(id,existing.get(0));
            }
        }
        long deadline=System.nanoTime()+500_000_000L;
        var rows=jdbc.query(connection->{var statement=connection.prepareStatement(sql);statement.setQueryTimeout(1);for(int i=0;i<args.size();i++)statement.setObject(i+1,args.get(i));return statement;},new ColumnMapRowMapper());
        List<Map<String,Object>> found=new ArrayList<>();Map<String,Object> last=null;int scanned=0;boolean budgetStop=false;
        for(var row:rows){if(scanned>=500 || System.nanoTime()>deadline){budgetStop=true;break;} scanned++;last=row;
            long id=((Number)row.get("id")).longValue();
            if(r.kind()==OptionDtos.ReplacementKind.ITEM){
                if(id==r.target().productId())continue;
                var banned=ReplacementPublicationService.excluded(history).getOrDefault(r.requirementId().toString(),List.of());if(banned.contains(Long.toString(id)))continue;
            }
            if(Boolean.TRUE.equals(r.replaceAllProducts()) && base.keySet().stream().anyMatch(k->k.endsWith(":"+id)))continue;
            try {
                var schema=AttributeSchemaSupport.parseStored(map(row.get("attribute_schema")));var attributes=map(row.get("attributes"));
                AttributeSchemaSupport.validateProductAttributes(schema,attributes);AttributeSchemaSupport.validateRequirement(requirement,schema);
                AttributeSchemaSupport.evaluateHardConstraints(requirement,schema,attributes,id);
                if(task.getBudget()!=null && ((BigDecimal)row.get("price")).multiply(BigDecimal.valueOf(quantity)).compareTo(task.getBudget())>0)continue;
                if(r.kind()==OptionDtos.ReplacementKind.ITEM && !fitsReplacement(task,model,r,base,retainedProducts,row,quantity))continue;
                Map<String,Object> candidate=new LinkedHashMap<>();candidate.put("productId",id);candidate.put("name",row.get("name"));candidate.put("price",row.get("price").toString());candidate.put("stock",row.get("stock"));
                candidate.put("attributes",attributes);candidate.put("attributesVersion",row.get("attributes_version"));candidate.put("schemaVersion",row.get("attribute_schema_version"));
                if(r.strategy()==OptionStrategy.NEWEST)candidate.put("releaseFact",jdbc.queryForMap("SELECT * FROM om_product_release_facts WHERE product_id=?",id));
                if(metric!=null)candidate.put("salesMetric",Map.of("metricRunId",metric,"units30d",evidence.units(metric,id),"dataKind","DEMO",
                    "windowStart",RecommendationEvidenceService.time(metricSnapshot.get("window_start")).toString(),
                    "windowEnd",RecommendationEvidenceService.time(metricSnapshot.get("window_end")).toString(),
                    "asOf",RecommendationEvidenceService.time(metricSnapshot.get("as_of")).toString()));
                found.add(candidate);
            } catch(V2ApiException invalid){if(invalid.getStatus()!=400)throw invalid;}
            if(found.size()>=limit)break;
        }
        boolean more=scanned<rows.size();String after=null;
        if(more && last!=null){Map<String,Object> next=new LinkedHashMap<>();next.put("hash",hash);next.put("rank",last.get("ranking_value").toString());next.put("price",last.get("price").toString());next.put("id",last.get("id"));next.put("metric",metric);next.put("expires",Instant.now().plusSeconds(900).getEpochSecond());after=encode(next);}
        Map<String,Object> result=new LinkedHashMap<>();result.put("products",found);result.put("after",after);result.put("hasMore",more);result.put("scanned",scanned);result.put("truncated",budgetStop);result.put("stopReason",budgetStop?"SEARCH_TRUNCATED":more?"PAGE_LIMIT":"EXHAUSTED");result.put("observedAt",Instant.now().toString());result.put("metricRunId",metric);return result;
    }
    private Map<String,Object> empty(String reason){return Map.of("products",List.of(),"hasMore",false,"scanned",0,"truncated",false,"stopReason",reason);}
    private boolean fitsReplacement(OmSelectionTask task,SelectionRequirements.Model model,RecommendationDtos.SearchRequest r,
            Map<String,Integer> original,Map<Long,Map<String,Object>> stored,Map<String,Object> candidate,int quantity){
        long candidateId=((Number)candidate.get("id")).longValue();
        String added=r.requirementId()+":"+candidateId;
        Map<String,Integer> allocations=new TreeMap<>(original);
        allocations.remove(r.requirementId()+":"+r.target().productId());
        if(allocations.containsKey(added))return false;
        allocations.put(added,quantity);
        Map<Long,Integer> totals=new HashMap<>();Map<UUID,Map<String,Object>> attributes=new HashMap<>();
        Map<UUID,Integer> allocatedProducts=new HashMap<>();BigDecimal sum=BigDecimal.ZERO;
        for(var cell:allocations.entrySet()){
            int separator=cell.getKey().lastIndexOf(':');UUID requirement=UUID.fromString(cell.getKey().substring(0,separator));
            long product=Long.parseLong(cell.getKey().substring(separator+1));
            var row=product==candidateId?candidate:stored.get(product);
            if(row==null || ((Number)row.get("status")).intValue()!=1 || row.containsKey("category_status") && ((Number)row.get("category_status")).intValue()!=1)return false;
            var attrs=map(row.get("attributes"));var schema=AttributeSchemaSupport.parseStored(map(row.get("attribute_schema")));
            var req=model.item(requirement);AttributeSchemaSupport.validateProductAttributes(schema,attrs);
            if(!req.categoryId().equals(((Number)row.get("category_id")).longValue()) || !req.productType().equals(attrs.get("product_type")))return false;
            AttributeSchemaSupport.evaluateHardConstraints(req,schema,attrs,product);
            attributes.putIfAbsent(requirement,attrs);allocatedProducts.merge(requirement,1,Integer::sum);
            totals.merge(product,cell.getValue(),Integer::sum);
            sum=sum.add(((BigDecimal)row.get("price")).multiply(BigDecimal.valueOf(cell.getValue())));
        }
        if(task.getBudget()!=null && sum.compareTo(task.getBudget())>0)return false;
        for(var e:totals.entrySet())if(e.getValue()>99 || e.getValue()>((Number)(e.getKey()==candidateId?candidate:stored.get(e.getKey())).get("stock")).intValue())return false;
        for(var rule:model.compatibilityRules()){
            if(allocatedProducts.getOrDefault(rule.deviceRequirementId(),0)!=1 || allocatedProducts.getOrDefault(rule.accessoryRequirementId(),0)!=1)return false;
            AttributeSchemaSupport.checkChargingConnector(model.item(rule.deviceRequirementId()),attributes.get(rule.deviceRequirementId()),model.item(rule.accessoryRequirementId()),attributes.get(rule.accessoryRequirementId()));
        }
        return true;
    }
    public Map<String,Object> capabilities(Long user,String taskId){
        List<Map<String,Object>> strategies=new ArrayList<>();
        for(var strategy:List.of(OptionStrategy.BUDGET,OptionStrategy.NEWEST,OptionStrategy.POPULAR)){
            boolean available=true;String reason="AVAILABLE";Object asOf=null;
            try{
                if(strategy==OptionStrategy.NEWEST){
                    if("DISABLED".equals(facts.domain()))throw RecommendationEvidenceService.unavailable("DISABLED");
                    Long count=jdbc.queryForObject("SELECT COUNT(*) FROM om_product_release_facts WHERE release_date IS NOT NULL"+("DEMO".equals(facts.domain())?"":" AND source_kind<>'DEMO'"),Long.class);
                    if(count==null || count==0)throw RecommendationEvidenceService.unavailable("MISSING_RELEASE_FACTS");
                }
                if(strategy==OptionStrategy.POPULAR){var metric=evidence.metric(null);asOf=RecommendationEvidenceService.time(metric.get("as_of")).toString();
                    Long total=jdbc.queryForObject("SELECT COALESCE(SUM(units_30d),0) FROM om_sales_metric_items WHERE metric_run_id=?",Long.class,metric.get("id"));
                    if(total==null || total==0)throw RecommendationEvidenceService.unavailable("NO_SALES_SAMPLE");}
                if(taskId!=null){var task=tasks.findOwned(V2Validation.requireUuid(taskId,"taskId"),user).orElseThrow(()->V2ApiException.notFound("任务不存在"));
                    boolean hasPositiveSales=false;
                    for(var req:SelectionRequirements.parse(task.getRequirements()).items()){
                        var found=search(user,taskId,new RecommendationDtos.SearchRequest(task.getRequirementsVersion(),strategy,req.requirementId(),null,null,null,null,null,null,null,1));
                        if(((List<?>)found.get("products")).isEmpty())throw RecommendationEvidenceService.unavailable(Boolean.TRUE.equals(found.get("truncated"))?"SEARCH_TRUNCATED":"NO_CANDIDATES");
                        if(strategy==OptionStrategy.POPULAR){
                            var candidate=(Map<?,?>)((List<?>)found.get("products")).get(0);
                            var sales=(Map<?,?>)candidate.get("salesMetric");
                            hasPositiveSales|=((Number)sales.get("units30d")).longValue()>0;
                        }
                    }
                    if(strategy==OptionStrategy.POPULAR && !hasPositiveSales)throw RecommendationEvidenceService.unavailable("NO_SALES_SAMPLE");
                }
            }catch(V2ApiException unavailable){if(unavailable.getStatus()==404)throw unavailable;available=false;reason=unavailable.getExtra().getOrDefault("reason",unavailable.getMessage()).toString();}
            Map<String,Object> entry=new LinkedHashMap<>();entry.put("code",strategy.name());entry.put("available",available);entry.put("reason",reason);entry.put("dataKind",facts.domain());entry.put("asOf",asOf);strategies.add(entry);
        }
        return Map.of("strategies",strategies,"budgetBasis","PRODUCT_SUBTOTAL","defaultLimit",12,"maxLimit",50,"maxScan",500);
    }
    private List<Map<String,Object>> allocations(Object raw){try{return json.readValue(raw.toString(),new com.fasterxml.jackson.core.type.TypeReference<>(){});}catch(Exception e){throw V2ApiException.internal("方案分配读取失败");}}
    private Map<String,Object> map(Object raw){try{return json.readValue(raw.toString(),new com.fasterxml.jackson.core.type.TypeReference<>(){});}catch(Exception e){throw V2ApiException.invalidArgument("商品属性不完整");}}
    private String encode(Map<String,Object> data){try{String body=Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(data));return body+"."+sign(body);}catch(Exception e){throw V2ApiException.internal("游标生成失败");}}
    private String sign(String body)throws Exception{var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(properties.getServiceToken().getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));}
    private Map<String,Object> decode(String raw,String hash){try{if(raw.length()>8192)throw new IllegalArgumentException();var parts=raw.split("\\.");if(parts.length!=2 || !java.security.MessageDigest.isEqual(sign(parts[0]).getBytes(StandardCharsets.UTF_8),parts[1].getBytes(StandardCharsets.UTF_8)))throw new IllegalArgumentException();Map<String,Object> data=json.readValue(Base64.getUrlDecoder().decode(parts[0]),new com.fasterxml.jackson.core.type.TypeReference<>(){});if(!hash.equals(data.get("hash")) || ((Number)data.get("expires")).longValue()<=Instant.now().getEpochSecond())throw new IllegalArgumentException();return data;}catch(Exception e){throw new V2ApiException(400,"SEARCH_CURSOR_INVALID",false,"游标无效或已过期");}}
}
