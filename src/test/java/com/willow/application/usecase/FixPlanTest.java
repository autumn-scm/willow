package com.willow.application.usecase;

import com.willow.domain.model.FileChange;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FixPlanTest {

    @Test
    void aLargeModuleIsCutIntoStepsOfAtMostThreeFilesInPlanOrder() {
        FixPlan plan = new FixPlan("Add cancel", "Add cancel", List.of(
                file("A.java", "shipment"), file("B.java", "shipment"), file("C.java", null),
                file("D.java", "Shipment"), file("E.java", "shipment")), Map.of(), Map.of(), List.of());

        assertThat(plan.steps()).extracting(step -> step.stream().map(plannedFile -> plannedFile.path()).toList())
                .containsExactly(List.of("A.java", "B.java", "D.java"), List.of("E.java"), List.of("C.java"));
    }

    private static FixPlan.PlannedFile file(String path, String module) {
        return new FixPlan.PlannedFile(path, FileChange.Action.UPDATE, module, "change it");
    }
}
