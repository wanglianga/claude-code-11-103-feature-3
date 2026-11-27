package com.medwaste.split;

import com.medwaste.auth.AppUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * feature-3 收运委托分流与重新确认。
 * 同一组能力提供多组路径别名（delegations / diversions / sub-mandates / pickup-claims），
 * 请求体字段也做了常见命名兼容，便于界面、验收脚本与不同调用方对照。
 */
@RestController
public class SplitController {

    private final SplitService split;

    public SplitController(SplitService split) {
        this.split = split;
    }

    private AppUser userOrNull(HttpServletRequest req) {
        Object u = req.getAttribute("currentUser");
        return u instanceof AppUser a ? a : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(Map<String, Object> body) {
        return body == null ? Map.of() : body;
    }

    // ================= 样例夹具 / 播种 =================

    @PostMapping({
            "/api/delegations/setup",
            "/api/diversions/setup",
            "/api/feature3/setup",
            "/api/split/setup",
            "/api/dev/feature3/setup"
    })
    public Map<String, Object> setup(@RequestBody(required = false) Map<String, Object> b,
                                     HttpServletRequest req) {
        Map<String, Object> body = body(b);
        String tag = body.get("tag") == null ? null : body.get("tag").toString();
        if (tag == null && body.get("sampleTag") != null) tag = body.get("sampleTag").toString();
        return split.setupFixture(tag, userOrNull(req));
    }

    // ================= 委托 / 分流案查询 =================

    @GetMapping({"/api/delegations", "/api/diversions", "/api/split/cases"})
    public List<Map<String, Object>> list() {
        return split.listDelegations();
    }

    @GetMapping("/api/sub-mandates")
    public List<Map<String, Object>> subs(@RequestParam(required = false) String status) {
        return split.listSubMandates(status);
    }

    @GetMapping("/api/submandates")
    public List<Map<String, Object>> subsAlias(@RequestParam(required = false) String status) {
        return split.listSubMandates(status);
    }

    @GetMapping("/api/mandates/{code}")
    public Map<String, Object> mandate(@PathVariable String code) {
        return split.mandateDetail(code);
    }

    @GetMapping({
            "/api/delegations/{code}",
            "/api/diversions/{code}",
            "/api/split/cases/{code}",
            "/api/mandates/{code}/delegation",
            "/api/mandates/{code}/split"
    })
    public Map<String, Object> detail(@PathVariable String code) {
        return split.delegationDetail(code);
    }

    @GetMapping({"/api/delegations/{code}/plans", "/api/diversions/{code}/plans"})
    public Map<String, Object> plans(@PathVariable String code) {
        return split.plansOf(code);
    }

    // ================= 计划落地 / 建子委托 =================

    @PostMapping({
            "/api/delegations/{code}/plans/{planId}/instantiate",
            "/api/delegations/{code}/plans/{planId}",
            "/api/diversions/{code}/plans/{planId}/instantiate"
    })
    public Map<String, Object> instantiatePath(@PathVariable String code,
                                               @PathVariable String planId,
                                               @RequestBody(required = false) Map<String, Object> b,
                                               HttpServletRequest req) {
        return split.instantiatePlan(code, planId, body(b), userOrNull(req));
    }

    @PostMapping({"/api/delegations/{code}/instantiate", "/api/delegations/{code}/apply-plan"})
    public Map<String, Object> instantiateBody(@PathVariable String code,
                                               @RequestBody(required = false) Map<String, Object> b,
                                               HttpServletRequest req) {
        Map<String, Object> body = body(b);
        String planId = body.getOrDefault("planId", body.getOrDefault("plan", "X_ONLY")).toString();
        return split.instantiatePlan(code, planId, body, userOrNull(req));
    }

    @PostMapping({
            "/api/delegations/{code}/sub-mandates",
            "/api/delegations/{code}/split",
            "/api/diversions/{code}/sub-mandates",
            "/api/mandates/{code}/sub-mandates"
    })
    public Map<String, Object> createUnder(@PathVariable String code,
                                           @RequestBody(required = false) Map<String, Object> b,
                                           HttpServletRequest req) {
        return split.createSub(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates", "/api/submandates", "/api/split/sub-mandates"})
    public Map<String, Object> createRoot(@RequestBody(required = false) Map<String, Object> b,
                                          HttpServletRequest req) {
        Map<String, Object> body = body(b);
        String code = first(body, "delegationCode", "mandateCode", "caseCode", "parentMandateCode", "delegation");
        if (code == null) {
            throw com.medwaste.common.ApiException.badRequest("DELEGATION_REQUIRED",
                    "请在请求体提供 delegationCode / mandateCode");
        }
        return split.createSub(code, body, userOrNull(req));
    }

    @GetMapping({"/api/sub-mandates/{code}", "/api/submandates/{code}"})
    public Map<String, Object> subDetail(@PathVariable String code) {
        return split.subDetail(code);
    }

    private static String first(Map<String, Object> b, String... keys) {
        for (String k : keys) {
            Object v = b.get(k);
            if (v != null && !v.toString().isBlank()) return v.toString();
        }
        return null;
    }

    // ================= 子委托流转 =================

    @PostMapping({"/api/sub-mandates/{code}/issue", "/api/sub-mandates/{code}/send",
            "/api/submandates/{code}/issue"})
    public Map<String, Object> issue(@PathVariable String code,
                                     @RequestBody(required = false) Map<String, Object> b,
                                     HttpServletRequest req) {
        return split.issue(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/confirm", "/api/sub-mandates/{code}/accept",
            "/api/submandates/{code}/confirm"})
    public Map<String, Object> confirm(@PathVariable String code,
                                       @RequestBody(required = false) Map<String, Object> b,
                                       HttpServletRequest req) {
        return split.confirm(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/withdraw", "/api/submandates/{code}/withdraw"})
    public Map<String, Object> withdraw(@PathVariable String code,
                                        @RequestBody(required = false) Map<String, Object> b,
                                        HttpServletRequest req) {
        return split.withdraw(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/revoke", "/api/sub-mandates/{code}/cancel",
            "/api/submandates/{code}/revoke"})
    public Map<String, Object> revoke(@PathVariable String code,
                                      @RequestBody(required = false) Map<String, Object> b,
                                      HttpServletRequest req) {
        return split.revoke(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/approve", "/api/sub-mandates/{code}/approval",
            "/api/sub-mandates/{code}/authorize", "/api/submandates/{code}/approve"})
    public Map<String, Object> approve(@PathVariable String code,
                                       @RequestBody(required = false) Map<String, Object> b,
                                       HttpServletRequest req) {
        return split.approve(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/receive", "/api/sub-mandates/{code}/intake",
            "/api/submandates/{code}/receive"})
    public Map<String, Object> receive(@PathVariable String code,
                                       @RequestBody(required = false) Map<String, Object> b,
                                       HttpServletRequest req) {
        return split.receive(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/mark-pending", "/api/sub-mandates/{code}/pending",
            "/api/sub-mandates/{code}/queue"})
    public Map<String, Object> pending(@PathVariable String code, HttpServletRequest req) {
        return split.markPending(code, userOrNull(req));
    }

    @PostMapping({"/api/sub-mandates/{code}/complete", "/api/sub-mandates/{code}/finish",
            "/api/sub-mandates/{code}/issue-receipt"})
    public Map<String, Object> complete(@PathVariable String code,
                                        @RequestBody(required = false) Map<String, Object> b,
                                        HttpServletRequest req) {
        return split.complete(code, body(b), userOrNull(req));
    }

    // ================= 子委托完成回执失效 =================

    @PostMapping({"/api/sub-receipts/{code}/withdraw", "/api/sub-mandate-receipts/{code}/withdraw"})
    public Map<String, Object> receiptWithdraw(@PathVariable String code,
                                              @RequestBody(required = false) Map<String, Object> b,
                                              HttpServletRequest req) {
        return split.invalidateSubReceipt(code, false, body(b), userOrNull(req));
    }

    @PostMapping({"/api/sub-receipts/{code}/lose", "/api/sub-mandate-receipts/{code}/lose"})
    public Map<String, Object> receiptLose(@PathVariable String code,
                                          @RequestBody(required = false) Map<String, Object> b,
                                          HttpServletRequest req) {
        return split.invalidateSubReceipt(code, true, body(b), userOrNull(req));
    }

    // ================= 领取清单 =================

    @GetMapping({"/api/pickup-claims/{code}", "/api/claims/{code}"})
    public Map<String, Object> claim(@PathVariable String code) {
        return split.claimDetail(code);
    }

    @PostMapping({"/api/pickup-claims/{code}/verify", "/api/claims/{code}/verify",
            "/api/pickup-claims/{code}/check"})
    public Map<String, Object> verifyClaim(@PathVariable String code,
                                           @RequestBody(required = false) Map<String, Object> b,
                                           HttpServletRequest req) {
        return split.verifyClaim(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/pickup-claims/{code}/scan", "/api/claims/{code}/scan"})
    public Map<String, Object> scanClaim(@PathVariable String code,
                                         @RequestBody(required = false) Map<String, Object> b,
                                         HttpServletRequest req) {
        Map<String, Object> body = body(b);
        String scan = first(body, "scanCode", "boxCode", "code");
        return split.scanClaim(code, scan, userOrNull(req));
    }

    @PostMapping({"/api/pickup-claims/{code}/load", "/api/claims/{code}/load"})
    public Map<String, Object> loadClaim(@PathVariable String code,
                                         @RequestBody(required = false) Map<String, Object> b,
                                         HttpServletRequest req) {
        return split.loadClaim(code, body(b), userOrNull(req));
    }

    @PostMapping({"/api/pickup-claims/{code}/handover", "/api/pickup-claims/{code}/handoff",
            "/api/pickup-claims/{code}/confirm-handover", "/api/claims/{code}/handover"})
    public Map<String, Object> handoverClaim(@PathVariable String code,
                                             @RequestBody(required = false) Map<String, Object> b,
                                             HttpServletRequest req) {
        return split.handoverClaim(code, body(b), userOrNull(req));
    }

    // ================= 已装车包件的现场交接 =================

    @PostMapping({
            "/api/delegations/{code}/onsite-handovers",
            "/api/delegations/{code}/onsite-handover",
            "/api/diversions/{code}/onsite-handovers"
    })
    public Map<String, Object> onsite(@PathVariable String code,
                                      @RequestBody(required = false) Map<String, Object> b,
                                      HttpServletRequest req) {
        return split.onsiteHandover(code, body(b), userOrNull(req));
    }
}
