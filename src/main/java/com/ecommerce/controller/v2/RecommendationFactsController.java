package com.ecommerce.controller.v2;
import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.RecommendationDtos;
import com.ecommerce.service.v2.RecommendationFactsService;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
@RestController
@RequiredArgsConstructor
public class RecommendationFactsController {
    private final RecommendationFactsService facts;
    private final com.ecommerce.service.v2.RecommendationSearchService search;
    @GetMapping("/v2/agent/recommendation-capabilities")
    public ApiResponse<Map<String,Object>> capabilities(Authentication a,@RequestParam(required=false) String taskId){return ApiResponse.success(search.capabilities((Long)a.getPrincipal(),taskId));}
    @PostMapping("/v2/agent/tasks/{taskId}/candidate-search")
    public ApiResponse<Map<String,Object>> search(Authentication a,@PathVariable String taskId,
        @Valid @RequestBody RecommendationDtos.SearchRequest r){return ApiResponse.success(search.search((Long)a.getPrincipal(),taskId,r));}
    @PutMapping("/v2/agent/admin/products/{productId}/release-fact")
    public ApiResponse<Map<String,Object>> release(Authentication a,@PathVariable Long productId,
            @Valid @RequestBody RecommendationDtos.ReleaseRequest r){return ApiResponse.success(facts.release((Long)a.getPrincipal(),productId,r));}
    @DeleteMapping("/v2/agent/admin/products/{productId}/release-fact")
    public ApiResponse<Map<String,Object>> delete(Authentication a,@PathVariable Long productId,@RequestParam Long expectedVersion){
        if(expectedVersion<0)throw com.ecommerce.exception.V2ApiException.invalidArgument("版本不能为负数");
        return ApiResponse.success(facts.release((Long)a.getPrincipal(),productId,new RecommendationDtos.ReleaseRequest(expectedVersion,null,null,null)));}
    @PostMapping("/v2/agent/admin/recommendation-metrics/refresh")
    public ApiResponse<Map<String,Object>> refresh(Authentication a){return ApiResponse.success(facts.refresh((Long)a.getPrincipal()));}
}
