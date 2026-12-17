package com.willow.adapter.in.web;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;

@Controller
public class DashboardController {

    private final DashboardMetricsService metricsService;

    private final DashboardTaskService taskService;

    public DashboardController(DashboardMetricsService metricsService, DashboardTaskService taskService) {
        this.metricsService = metricsService;
        this.taskService = taskService;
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
        model.addAttribute("overview", taskService.overview(projectId, summary.weeks()));
        return "dashboard";
    }

    @GetMapping("/dashboard/tasks")
    public String tasks(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String issue,
            @RequestParam(required = false) String mr,
            @RequestParam(defaultValue = "1") int page,
            Model model) {
        model.addAttribute("result", taskService.search(project, issue, mr, page));
        return "tasks";
    }

    @GetMapping("/dashboard/item")
    public String item(
            @RequestParam String projectId,
            @RequestParam String type,
            @RequestParam String iid,
            Model model) {
        model.addAttribute("item", taskService.item(projectId, type, iid)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No runs for this item")));
        return "item";
    }

    @GetMapping("/api/metrics/summary")
    @ResponseBody
    public DashboardMetricsService.Summary metricsSummary(
            @RequestParam(required = false) String projectId,
            @RequestParam(defaultValue = "4") int weeks) {
        return metricsService.summary(projectId, weeks);
    }
}
