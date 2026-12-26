package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.*;
import com.ecommerce.entity.*;
import com.ecommerce.repository.*;
import com.ecommerce.exception.V2ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** 正式换荐入口：先锁定基准并验证范围，成功后才发布和累积排除。 */
@Service
@RequiredArgsConstructor
@Transactional
public class ReplacementPublicationService {
    private final OptionGroupService state;
    private final AgentOptionReplacementService publisher;
    private final UserRepository users;
    private final RecommendationEvidenceService rankingEvidence;
    private final OmPlanOptionRepository options;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository items;
    private final OmTaskMutationRepository mutations;

    public OptionDtos.OperationResponse<OptionDtos.OptionsView> replace(Long user, String taskId, String optionId,
            OptionDtos.ReplacementRequest r, String run, String owner) {
        String task=V2Validation.requireUuid(taskId,"taskId"), oid=V2Validation.requireUuid(optionId,"optionId");
        String rid=V2Validation.requireUuid(r.clientRequestId(),"clientRequestId");
        V2Validation.requireUuid(r.basePlanId(),"basePlanId");
        // 排序商品和分配，报告计数不参与 BUDGET 业务身份。
        var canonicalItems=r.items().stream().sorted(Comparator.comparing(PlanDtos.ItemRequest::productId))
            .map(i -> Map.of("productId",i.productId(),"allocations",i.requirementAllocations().stream()
                .sorted(Comparator.comparing(a -> a.requirementId().toString())).toList())).toList();
        Map<String,Object> hashBody=new LinkedHashMap<>();
        hashBody.put("contract","replacement-v1");hashBody.put("task",task);hashBody.put("option",oid);
        hashBody.put("requirements",r.expectedRequirementsVersion());hashBody.put("revision",r.expectedOptionRevision());
        hashBody.put("base",r.basePlanId());hashBody.put("kind",r.kind());hashBody.put("target",r.target());
        hashBody.put("all",r.replaceAllProducts());hashBody.put("strategy",r.strategy());hashBody.put("items",canonicalItems);
        if(r.evidenceContext()!=null) { hashBody.put("metricRunId",r.evidenceContext().metricRunId());hashBody.put("releaseFactVersions",r.evidenceContext().releaseFactVersions()==null?List.of():r.evidenceContext().releaseFactVersions().stream().sorted(Comparator.comparing(OptionDtos.ReleaseFactVersion::productId)).toList()); }
        String hash=SelectionCanonical.multiHash(hashBody);
        V2Users.lockActive(users,user);
        var conversation=state.lockConversation(task,user);var locked=state.lockTask(task,user);
        var replay=mutations.findByTaskIdAndClientRequestId(task,rid).orElse(null);
        if(replay!=null) return receipt(user,task,rid,hash,replay,true);
        state.requireNotArchived(conversation);RunLeaseGuard.requireWritable(conversation,run,owner);
        if(locked.getStatus().isTerminal()) throw conflict("TASK_CLOSED");
        if(locked.getRecommendationMode()!=RecommendationMode.MULTI) throw conflict("TASK_MODE_CONFLICT");
        OptionInvariants.requireRequirementsVersion(locked,r.expectedRequirementsVersion());
        var option=state.lockOptionOwned(user,task,oid);
        OptionInvariants.requireOptionRevision(option,r.expectedOptionRevision());
        if(!r.basePlanId().equals(option.getCurrentPlanId())) throw conflict("OPTION_VERSION_CONFLICT");
        if(!Objects.equals(option.getGroupId(),locked.getOptionGroupId())) throw conflict("REQUIREMENTS_VERSION_CONFLICT");
        OptionStrategy strategy=option.getStrategy();
        if(strategy==OptionStrategy.LEGACY) {
            if(r.strategy()==null) throw V2ApiException.invalidArgument("兼容槽位首次换荐需明确策略");
            strategy=r.strategy();
        } else if(r.strategy()!=null && strategy!=r.strategy()) throw V2ApiException.invalidArgument("不能改变槽位策略");

        var before=matrix(items.findByPlanIdOrderByProductIdAsc(r.basePlanId()));
        var after=requestMatrix(r.items());
        if(r.kind()==OptionDtos.ReplacementKind.ITEM) {
            if(r.target()==null || Boolean.TRUE.equals(r.replaceAllProducts())) scopeError();
            ReplacementScope.item(before,after,r.target().requirementId()+":"+r.target().productId());
        } else if(r.target()!=null) scopeError();
        Set<Long> beforeProducts=products(before), afterProducts=products(after);
        if(Boolean.TRUE.equals(r.replaceAllProducts()) && !Collections.disjoint(beforeProducts,afterProducts)) scopeError();
        String display=display(after), allocation=SelectionCanonical.multiHash(new TreeMap<>(after));
        if(display.equals(display(before))) throw conflict("DUPLICATE_COMBINATION");
        for(var other:options.findAllByGroupIdOrderBySlotNoAsc(option.getGroupId())) {
            if(!other.getId().equals(oid) && other.getStatus()==PlanOptionStatus.ACTIVE
                && display.equals(display(matrix(items.findByPlanIdOrderByProductIdAsc(other.getCurrentPlanId())))))
                throw conflict("DUPLICATE_COMBINATION");
        }
        var history=copy(option.getExclusionState());
        var combinations=combos(history);var excluded=excluded(history);
        if(limitReached(history)) throw conflict("EXCLUSION_LIMIT_REACHED");
        if(r.kind()==OptionDtos.ReplacementKind.WHOLE) {
            if(combinations.stream().anyMatch(c -> display.equals(c.get("displayHash")) || allocation.equals(c.get("allocationHash"))))
                throw conflict("DUPLICATE_COMBINATION");
        } else {
            String requirement=r.target().requirementId().toString();
            Set<String> banned=new LinkedHashSet<>(excluded.getOrDefault(requirement,List.of()));
            banned.add(r.target().productId().toString());
            for(var e:after.entrySet()) if(e.getKey().startsWith(requirement+":") && !before.containsKey(e.getKey())
                && banned.contains(e.getKey().substring(e.getKey().lastIndexOf(':')+1))) throw conflict("DUPLICATE_COMBINATION");
            excluded.put(requirement,new ArrayList<>(banned));
        }
        Map<String,String> previous=Map.of("displayHash",display(before),"allocationHash",SelectionCanonical.multiHash(new TreeMap<>(before)));
        if(!combinations.contains(previous)) combinations.add(previous);
        history.put("combinations",combinations);history.put("items",excluded);
        option.setStrategy(strategy);
        var result=publisher.replace(user,task,oid,r.items(),null,rid,run,owner,
            r.expectedRequirementsVersion(),r.expectedOptionRevision(),r.basePlanId());
        var published=plans.findById(result.planId()).orElseThrow();
        published.setRecommendationEvidence(rankingEvidence.evidence(strategy,r.items().stream().map(PlanDtos.ItemRequest::productId).toList(),r.evidenceContext()));
        option.setExclusionState(history);
        state.recordMutation(locked,"REPLACE_OPTION",rid,hash,result.planId());
        var receipt = mutations.findByTaskIdAndClientRequestId(task,rid).orElseThrow();
        var refs = new LinkedHashMap<>(receipt.getResultRefs());
        refs.put("optionId",oid);refs.put("optionRevision",result.revision());refs.put("planId",result.planId());
        receipt.setResultRefs(refs);
        return receipt(user,task,rid,hash,mutations.findByTaskIdAndClientRequestId(task,rid).orElseThrow(),false);
    }

    public OptionDtos.OperationResponse<OptionDtos.OptionsView> reset(Long user,String taskId,String optionId,
            OptionDtos.ResetExclusionsRequest r,String run,String owner) {
        String task=V2Validation.requireUuid(taskId,"taskId"),oid=V2Validation.requireUuid(optionId,"optionId");
        String rid=V2Validation.requireUuid(r.clientRequestId(),"clientRequestId");
        String hash=SelectionCanonical.multiHash(Map.of("contract","reset-v1","task",task,"option",oid,
            "requirements",r.expectedRequirementsVersion(),"revision",r.expectedOptionRevision()));
        V2Users.lockActive(users,user);var conversation=state.lockConversation(task,user);var locked=state.lockTask(task,user);
        var replay=mutations.findByTaskIdAndClientRequestId(task,rid).orElse(null);
        if(replay!=null)return receipt(user,task,rid,hash,replay,true);
        state.requireNotArchived(conversation);RunLeaseGuard.requireMaybeDirect(conversation,run,owner);
        if(locked.getStatus().isTerminal())throw conflict("TASK_CLOSED");
        if(locked.getRecommendationMode()!=RecommendationMode.MULTI)throw conflict("TASK_MODE_CONFLICT");
        OptionInvariants.requireRequirementsVersion(locked,r.expectedRequirementsVersion());
        var option=state.lockOptionOwned(user,task,oid);OptionInvariants.requireOptionRevision(option,r.expectedOptionRevision());
        option.setExclusionState(null);option.setRevision(option.getRevision()+1);option.setUpdatedAt(V2Validation.now());
        state.saveTask(locked,V2Validation.now());state.recordMutation(locked,"RESET_EXCLUSIONS",rid,hash,oid);
        return receipt(user,task,rid,hash,mutations.findByTaskIdAndClientRequestId(task,rid).orElseThrow(),false);
    }
    private OptionDtos.OperationResponse<OptionDtos.OptionsView> receipt(Long user,String task,String rid,String hash,OmTaskMutation receipt,boolean replay) {
        if(!receipt.getRequestHash().equals(hash)) throw conflict("REQUEST_ID_CONFLICT");
        return new OptionDtos.OperationResponse<>(new OptionDtos.Operation(rid,replay,new OptionDtos.OperationResult(
            receipt.getResourceId(),receipt.getAppliedTaskVersion(),receipt.getAppliedRequirementsVersion(),
            receipt.getAppliedSelectionVersion(),receipt.getResultRefs())),state.read(user,task));
    }
    static Map<String,Integer> matrix(List<OmSelectionPlanItem> items) {
        Map<String,Integer> result=new TreeMap<>();
        for(var item:items) for(var a:item.getRequirementAllocations())
            result.put(a.get("requirementId")+":"+item.getProductId(),((Number)a.get("quantity")).intValue());
        return result;
    }
    private static Map<String,Integer> requestMatrix(List<PlanDtos.ItemRequest> items) {
        Map<String,Integer> result=new TreeMap<>();Set<Long> ids=new HashSet<>();
        for(var item:items) {
            if(!ids.add(item.productId())) scopeError();
            for(var a:item.requirementAllocations()) if(result.put(a.requirementId()+":"+item.productId(),a.quantity())!=null) scopeError();
        } return result;
    }
    static String display(Map<String,Integer> matrix) {
        Map<String,Integer> totals=new TreeMap<>();matrix.forEach((k,v)->totals.merge(k.substring(k.lastIndexOf(':')+1),v,Integer::sum));
        return SelectionCanonical.multiHash(totals);
    }
    private static Set<Long> products(Map<String,Integer> matrix) {
        Set<Long> ids=new HashSet<>();matrix.keySet().forEach(k->ids.add(Long.valueOf(k.substring(k.lastIndexOf(':')+1))));return ids;
    }
    @SuppressWarnings("unchecked") static Map<String,Object> copy(Map<String,Object> raw){return raw==null?new LinkedHashMap<>():new LinkedHashMap<>(raw);}
    @SuppressWarnings("unchecked") static List<Map<String,String>> combos(Map<String,Object> raw){return new ArrayList<>((List<Map<String,String>>)raw.getOrDefault("combinations",List.of()));}
    @SuppressWarnings("unchecked") static Map<String,List<String>> excluded(Map<String,Object> raw){return new LinkedHashMap<>((Map<String,List<String>>)raw.getOrDefault("items",Map.of()));}
    static boolean limitReached(Map<String,Object> raw){return raw!=null && (combos(raw).size()>=64 || excluded(raw).values().stream().anyMatch(v->v.size()>=64));}
    private static V2ApiException conflict(String code){return V2ApiException.conflict(code,"方案状态或换荐条件已变化，请重新读取");}
    private static void scopeError(){throw new V2ApiException(400,"REPLACEMENT_SCOPE_VIOLATED",false,"替换范围不正确");}
}
