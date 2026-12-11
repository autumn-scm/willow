package com.willow.adapter.in.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
public class DashboardController {

    private final DashboardMetricsService metricsService;

    public DashboardController(DashboardMetricsService metricsService) {
        this.metricsService = metricsService;
    }

    @GetMapping("/dashboard")
    public String dashboard(
            @RequestParam(required = false) String projectId,
            @RequestParam(defaultValue = "4") int weeks,
            Model model) {
        DashboardMetricsService.Summary summary = metricsService.summary(projectId, weeks);
        model.addAttribute("summary", summary);
        model.addAttribute("projectId", projectId);
        model.addAttribute("weeks", summary.weeks());
        return "dashboard";
    }

    @GetMapping("/api/metrics/summary")
    @ResponseBody
    public DashboardMetricsService.Summary metricsSummary(
            @RequestParam(required = false) String projectId,
            @RequestParam(defaultValue = "4") int weeks) {
        return metricsService.summary(projectId, weeks);
    }
}
