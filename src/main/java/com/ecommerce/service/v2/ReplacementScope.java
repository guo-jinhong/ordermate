package com.ecommerce.service.v2;
import java.util.*;
import com.ecommerce.exception.V2ApiException;
final class ReplacementScope {
    static void item(Map<String,Integer> before, Map<String,Integer> after, String target) {
        Integer quantity=before.get(target);
        if(quantity==null) fail();
        Map<String,Integer> retained=new HashMap<>(before); retained.remove(target);
        Map<String,Integer> added=new HashMap<>(after);
        for(var e:retained.entrySet()) {
            if(!Objects.equals(added.remove(e.getKey()),e.getValue())) fail();
        }
        if(added.size()!=1 || added.containsKey(target)) fail();
        var entry=added.entrySet().iterator().next();
        if(!entry.getKey().substring(0,entry.getKey().lastIndexOf(':')).equals(target.substring(0,target.lastIndexOf(':')))
            || !Objects.equals(entry.getValue(),quantity)) fail();
    }
    private static void fail(){throw new V2ApiException(400,"REPLACEMENT_SCOPE_VIOLATED",false,"替换只能修改目标需求中的指定商品分配");}
}
