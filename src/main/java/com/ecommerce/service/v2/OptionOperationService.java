package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.entity.OmTaskMutation;
import com.ecommerce.repository.OmTaskMutationRepository;
import com.ecommerce.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional
public class OptionOperationService {
    private final OptionGroupService groups;
    private final OmTaskMutationRepository mutations;
    private final UserRepository users;

    public OptionDtos.OperationResponse<OptionDtos.OptionsView> activate(Long user, String task, OptionDtos.ActivateRequest r, String run, String owner) {
        return execute(user, task, r.clientRequestId(), () -> groups.activate(user, task, r, run, owner));
    }
    public OptionDtos.OperationResponse<OptionDtos.OptionsView> publish(Long user, String task, OptionDtos.GroupCreateRequest r, String run, String owner) {
        return execute(user, task, r.clientRequestId(), () -> groups.publish(user, task, r, run, owner));
    }
    public OptionDtos.OperationResponse<OptionDtos.OptionsView> select(Long user, String task, String option, OptionDtos.SelectRequest r, String run, String owner) {
        return execute(user, task, r.clientRequestId(), () -> groups.select(user, task, option, r, run, owner));
    }
    public OptionDtos.OperationResponse<OptionDtos.OptionsView> updateRequirements(Long user, String task, OptionDtos.RequirementsUpdateRequest r, String run, String owner) {
        return execute(user, task, r.clientRequestId(), () -> groups.updateRequirements(user, task, r, run, owner));
    }
    private OptionDtos.OperationResponse<OptionDtos.OptionsView> execute(Long user, String task, String request, Runnable action) {
        task = V2Validation.requireUuid(task, "taskId");
        request = V2Validation.requireUuid(request, "clientRequestId");
        V2Users.lockActive(users, user);
        groups.lockConversation(task, user);
        groups.lockTask(task, user);
        boolean replayed = mutations.findByTaskIdAndClientRequestId(task, request).isPresent();
        action.run();
        OmTaskMutation receipt = mutations.findByTaskIdAndClientRequestId(task, request).orElseThrow();
        return new OptionDtos.OperationResponse<>(new OptionDtos.Operation(request, replayed,
                new OptionDtos.OperationResult(receipt.getResourceId(), receipt.getAppliedTaskVersion(),
                        receipt.getAppliedRequirementsVersion(), receipt.getAppliedSelectionVersion(), receipt.getResultRefs())), groups.read(user, task));
    }
}
