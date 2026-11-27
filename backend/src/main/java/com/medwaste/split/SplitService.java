package com.medwaste.split;

import com.medwaste.auth.AppUser;
import com.medwaste.common.ApiException;
import com.medwaste.common.Codes;
import com.medwaste.common.Db;
import com.medwaste.common.Jsonx;
import com.medwaste.common.Views;
import com.medwaste.custody.CustodyService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

/**
 * 收运委托分流与重新确认（feature-3）。
 *
 * <p>核心不变量：</p>
 * <ul>
 *   <li>以“完整包件（箱）集合”为办理单位，禁止开箱分装，不按抽象重量段办理；</li>
 *   <li>原委托保存完整包件集合、接收承诺、处理窗口、完成期限；</li>
 *   <li>能力变化只让受影响的“未执行”包件进入重约，已实接/完成包件保留真实去向；</li>
 *   <li>新接收方确认前，旧承诺/旧领取权不消失；改委托批准在单事务内核对“仍未装运”并撤销旧领取权、
 *       原子换发新领取清单（pickup_claim_items 部分唯一索引兜底“同一箱不能同时在两张 ACTIVE 清单”）；</li>
 *   <li>已装车（LOADED）包件不能被远程改成“仍在医院”，必须走明确现场交接；</li>
 *   <li>子委托经历 已接收 / 待处置 / 完成；原委托只有全部包件都有 VALID 完成回执才 COMPLETED。</li>
 * </ul>
 */
@Service
public class SplitService {

    private final Db db;
    private final CustodyService custody;

    public SplitService(Db db, CustodyService custody) {
        this.db = db;
        this.custody = custody;
    }

    // 样例固定时刻（当日分钟）：12:00=720，14:00=840，处理 60 分钟，截止 16:00=960
    public static final int NOON = 720;
    public static final int TWO_PM = 840;
    public static final int DEADLINE = 960;

    // ------------------------------------------------------------------
    // 基础工具
    // ------------------------------------------------------------------

    static String label(int minutes) {
        int m = Math.max(0, minutes);
        return String.format("%02d:%02d", m / 60, m % 60);
    }

    static Integer parseMinutes(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        String s = v.toString().trim();
        if (s.isBlank()) return null;
        if (s.matches("\\d+")) return Integer.parseInt(s);
        String t = s;
        if (t.contains("T")) t = t.substring(t.indexOf('T') + 1);
        if (t.contains(":")) {
            String[] p = t.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        }
        return null;
    }

    static String str(Map<String, Object> b, String... keys) {
        if (b == null) return null;
        for (String k : keys) {
            Object v = b.get(k);
            if (v != null && !v.toString().isBlank()) return v.toString().trim();
        }
        return null;
    }

    static List<String> strList(Map<String, Object> b, String... keys) {
        if (b == null) return List.of();
        for (String k : keys) {
            Object v = b.get(k);
            if (v instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object o : list) if (o != null && !o.toString().isBlank()) out.add(o.toString().trim());
                if (!out.isEmpty()) return out;
            } else if (v instanceof String s && !s.isBlank()) {
                return Arrays.stream(s.split("[,，\\s]+")).filter(x -> !x.isBlank()).toList();
            }
        }
        return List.of();
    }

    static BigDecimal decimal(Map<String, Object> b, String... keys) {
        String s = str(b, keys);
        if (s == null) return null;
        try { return new BigDecimal(s); } catch (Exception e) { return null; }
    }

    private String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
    }

    private Map<String, Object> caseRow(String code) {
        return db.one("SELECT * FROM delegation_cases WHERE code=? OR mandate_code=?", code, code);
    }

    private Map<String, Object> lockSub(String code) {
        return db.one("SELECT * FROM sub_mandates WHERE code=? FOR UPDATE", code);
    }

    /** 原始 JdbcTemplate 行里的 jsonb 是 PGobject，统一解析成字符串列表。 */
    private List<String> packageCodesOf(Map<String, Object> rawRow) {
        Object v = rawRow.get("package_codes");
        if (v == null) return List.of();
        if (v instanceof List<?> l) return l.stream().map(String::valueOf).toList();
        return Jsonx.readList(pgText(v)).stream().map(String::valueOf).toList();
    }

    private String pgText(Object pg) {
        if (pg == null) return "[]";
        if ("org.postgresql.util.PGobject".equals(pg.getClass().getName())) {
            try {
                Object val = pg.getClass().getMethod("getValue").invoke(pg);
                return val == null ? "[]" : val.toString();
            } catch (Exception e) {
                return "[]";
            }
        }
        return pg.toString();
    }

    // ------------------------------------------------------------------
    // 虚构基础数据：X / Y 处置厂、资质、厂账号、两辆车
    // ------------------------------------------------------------------

    @Transactional
    public void ensureFeatureOrgs() {
        if (db.maybeOne("SELECT id FROM orgs WHERE code='CL-X'").isEmpty()) {
            long x = db.insert("INSERT INTO orgs(code,name,org_type,info) VALUES (?,?,?,?::jsonb)",
                    "CL-X", "虚构市 X 处置厂（原定接收方）", "DISPOSAL",
                    "{\"feature3\":true,\"role\":\"ORIGINAL_PLANT\"}");
            db.insert("""
                    INSERT INTO qualifications(org_id,cert_no,qual_name,scope_note,valid_from,valid_to,status)
                    VALUES (?,'HW-X-F3-001','危险废物经营许可证（虚构）','HW01 医疗废物 / 高温蒸煮（题例 X）',
                            DATE '2026-01-01', DATE '2029-12-31','VALID')
                    """, x);
            user("plantx01", "X厂受理员·许诺", "PLANT", x, "X处置厂受理/核实员");
        }
        if (db.maybeOne("SELECT id FROM orgs WHERE code='CL-Y'").isEmpty()) {
            long y = db.insert("INSERT INTO orgs(code,name,org_type,info) VALUES (?,?,?,?::jsonb)",
                    "CL-Y", "虚构市 Y 处置厂（备选·已合格）", "DISPOSAL",
                    "{\"feature3\":true,\"role\":\"ALTERNATE_PLANT\"}");
            db.insert("""
                    INSERT INTO qualifications(org_id,cert_no,qual_name,scope_note,valid_from,valid_to,status)
                    VALUES (?,'HW-Y-F3-002','危险废物经营许可证（虚构）','HW01 医疗废物 / 高温蒸煮（题例 Y，已合格）',
                            DATE '2026-01-01', DATE '2029-12-31','VALID')
                    """, y);
            user("planty01", "Y厂受理员·严选", "PLANT", y, "Y处置厂受理员（独立授权/签收）");
        }
        // 两辆合格车（基线播种已有 X-A1201/X-A1202，这里仅兜底）
        Long t1 = db.maybeOne("SELECT id FROM orgs WHERE code='YS-AJ'")
                .map(r -> ((Number) r.get("id")).longValue()).orElse(null);
        if (db.maybeOne("SELECT id FROM vehicles WHERE plate_no='X-A1201'").isEmpty()) {
            db.insert("INSERT INTO vehicles(plate_no,transporter_org_id,driver_name,status) VALUES (?,?,?,'ACTIVE')",
                    "X-A1201", t1, "张强");
        }
        if (db.maybeOne("SELECT id FROM vehicles WHERE plate_no='X-A1202'").isEmpty()) {
            db.insert("INSERT INTO vehicles(plate_no,transporter_org_id,driver_name,status) VALUES (?,?,?,'ACTIVE')",
                    "X-A1202", t1, "李娜");
        }
    }

    private void user(String username, String display, String role, long orgId, String title) {
        if (db.maybeOne("SELECT id FROM app_users WHERE username=?", username).isPresent()) return;
        db.insert("""
                INSERT INTO app_users(username,password,display_name,role,org_id,title)
                VALUES (?, '123456', ?, ?, ?, ?)
                """, username, display, role, orgId, title);
    }

    /** /api/dev/reset 后播种的规范样例：稳定编号，三个完整箱各 40kg。 */
    @Transactional
    public Map<String, Object> seedCanonical() {
        ensureFeatureOrgs();
        return setupFixture("DEMO", null);
    }

    // ------------------------------------------------------------------
    // 样例夹具：精确构造题例（3×40kg，X 12:00/14:00 各 80，Y 12:00 80，截止16:00，两车各80）
    // ------------------------------------------------------------------

    @Transactional
    public Map<String, Object> setupFixture(String tag, AppUser actor) {
        ensureFeatureOrgs();
        String sfx = (tag == null || tag.isBlank()) ? suffix() : tag.trim().toUpperCase();
        String actorName = actor == null ? "系统播种" : actor.displayName();

        long hospitalOrg = ((Number) db.one("SELECT id FROM orgs WHERE code='YY-RH'").get("id")).longValue();
        Long transportOrg = db.maybeOne("SELECT id FROM orgs WHERE code='YS-AJ'")
                .map(r -> ((Number) r.get("id")).longValue()).orElse(null);
        Long driverId = db.maybeOne("SELECT id FROM app_users WHERE username='transport01'")
                .map(r -> ((Number) r.get("id")).longValue()).orElse(null);
        Long v1 = ((Number) db.one("SELECT id FROM vehicles WHERE plate_no='X-A1201'").get("id")).longValue();

        String mandateCode = "WT-F3-" + sfx;
        String caseCode = "FL-F3-" + sfx;

        // 原委托（先于装运成立：保存包件集合/承诺/窗口/期限），放宽 manifest 非空约束后允许无交接单
        db.insert("""
                INSERT INTO mandates(code,manifest_id,manifest_code,hospital_org_id,status,feature3)
                VALUES (?, NULL, NULL, ?, 'ACTIVE', TRUE)
                """, mandateCode, hospitalOrg);
        long mandateId = ((Number) db.one("SELECT id FROM mandates WHERE code=?", mandateCode).get("id")).longValue();

        long caseId = db.insert("""
                INSERT INTO delegation_cases(code,mandate_id,mandate_code,hospital_org_id,hospital_name,
                  title,deadline_minutes,deadline_label,status,original_plant_code,capacity_note,canonical,created_by_name)
                VALUES (?,?,?,?,?, ?,?, '16:00','OPEN','CL-X',?, ?,?)
                """,
                caseCode, mandateId, mandateCode, hospitalOrg, "虚构市仁和医院",
                "处置厂接收能力下调后的收运委托分流与重新确认（题例）",
                DEADLINE,
                "原厂 X 临时下调/错峰接收：12:00、14:00 各仅能为本委托保留 80kg/一炉（处理各 1 小时）；"
                        + "备选合格厂 Y 仅 12:00 可接 80kg。截止 16:00。",
                "DEMO".equals(sfx), actorName);

        // 三个完整箱，各净重 40（皮2 毛42），已封箱、仍在医院
        List<String> boxCodes = new ArrayList<>();
        List<Long> roundIds = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            String boxCode = "F3" + sfx + "-" + i;
            if (boxCode.length() > 40) boxCode = boxCode.substring(0, 40);
            String qr = boxCode + "#R1";
            boxCodes.add(boxCode);
            db.insert("""
                    INSERT INTO boxes(code,status,current_round_no,custody_party,custody_org_id,custody_user_name)
                    VALUES (?,'SEALED',1,'HOSPITAL',?,'王敏')
                    """, boxCode, hospitalOrg);
            long boxId = ((Number) db.one("SELECT id FROM boxes WHERE code=?", boxCode).get("id")).longValue();
            long roundId = db.insert("""
                    INSERT INTO box_rounds(box_id,box_code,round_no,qr_code,actual_tare_kg,status,
                      seal_gross_kg,recognized_net_kg,sealed_by_name,sealed_at,bags)
                    VALUES (?,?,1,?,2,'SEALED',42,40,'王敏',now(),?::jsonb)
                    """, boxId, boxCode, qr, Jsonx.write(List.of("F3-BAG-" + sfx + "-" + i)));
            roundIds.add(roundId);
            db.insert("""
                    INSERT INTO weight_records(logical_id,version,status,scope,stage,mode,box_round_id,box_code,
                      gross_kg,tare_box_kg,net_kg,expected_net_kg,diff_kg,recorded_by_name,confirmed_by_name)
                    VALUES (?,1,'EFFECTIVE','BOX','SEAL','BOX_DIRECT',?,?,42,2,40,40,0,'SC-H1','王敏')
                    """, "SEAL-" + boxCode, roundId, boxCode);
            db.insert("""
                    INSERT INTO delegation_packages(case_id,mandate_code,box_code,round_no,qr_code,seq,weight_kg)
                    VALUES (?,?,?,1,?,?,40)
                    """, caseId, mandateCode, boxCode, qr, i);
            custody.event("BOX", boxCode, "BOX_SEALED", "HOSPITAL", "HOSPITAL", hospitalOrg, "王敏",
                    "feature-3 样例：完整封箱 " + boxCode + "，净重 40kg；本功能不得开箱分装");
        }

        // 接收承诺 / 处理窗口
        commitment(caseId, mandateCode, "CL-X", "虚构市 X 处置厂（原定接收方）", "ORIGINAL", NOON, 80, 80);
        commitment(caseId, mandateCode, "CL-X", "虚构市 X 处置厂（原定接收方）", "ORIGINAL", TWO_PM, 80, 80);
        commitment(caseId, mandateCode, "CL-Y", "虚构市 Y 处置厂（备选·已合格）", "ALTERNATE", NOON, 80, 80);

        // 两辆本趟各为该委托保留 80kg 的合格车
        vehicleReservation(caseId, "X-A1201", "YS-AJ", "张强", 80, 1);
        vehicleReservation(caseId, "X-A1202", "YS-AJ", "李娜", 80, 1);

        // 原始交接清单（真实 manifests，SUBMITTED 待医院交车）+ 原始领取授权，便于“旧司机持原清单到场”
        String mdCode = Codes.next("MD");
        db.insert("""
                INSERT INTO manifests(code,hospital_org_id,transporter_org_id,vehicle_id,vehicle_plate,
                  transporter_user_id,transporter_name,status,submitted_at)
                VALUES (?,?,?,?,?,?,?, 'SUBMITTED', now())
                """, mdCode, hospitalOrg, transportOrg, v1, "X-A1201", driverId, "张强");
        long mdId = ((Number) db.one("SELECT id FROM manifests WHERE code=?", mdCode).get("id")).longValue();
        for (int i = 0; i < boxCodes.size(); i++) {
            db.insert("INSERT INTO manifest_items(manifest_id,box_round_id,box_code,round_no) VALUES (?,?,?,1)",
                    mdId, roundIds.get(i), boxCodes.get(i));
        }
        String claimCode = Codes.next("LQ");
        db.insert("""
                INSERT INTO pickup_claims(code,sub_mandate_code,mandate_code,transporter_org_id,transporter_name,
                  driver_name,vehicle_code,plant_code,list_label,core_manifest_code,package_codes,status,issued_by_name)
                VALUES (?,NULL,?,?,?, '张强','X-A1201','CL-X','X 厂原收运清单（旧领取权限）',?,?::jsonb,'ACTIVE','王敏')
                """, claimCode, mandateCode, transportOrg, "虚构市安捷医疗废物收运有限公司",
                mdCode, Jsonx.write(boxCodes));
        for (String bc : boxCodes) {
            db.insert("INSERT INTO pickup_claim_items(claim_code,box_code,status) VALUES (?,?, 'ACTIVE')", claimCode, bc);
        }
        custody.event("MANIFEST", mdCode, "ORIGINAL_LIST_ISSUED", "HOSPITAL", "TRANSPORTER", transportOrg, "王敏",
                "原委托 " + mandateCode + " 的 X 厂收运清单 " + mdCode + " / 领取授权 " + claimCode + "（三包件）");

        Map<String, Object> detail = delegationDetail(caseCode);
        Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("delegationCode", caseCode);
        fixture.put("mandateCode", mandateCode);
        fixture.put("originalManifestCode", mdCode);
        fixture.put("originalClaimCode", claimCode);
        fixture.put("plantX", "CL-X");
        fixture.put("plantY", "CL-Y");
        fixture.put("vehicles", List.of("X-A1201", "X-A1202"));
        fixture.put("boxCodes", boxCodes);
        detail.put("fixture", fixture);
        // 顶层再放一份常用标识，方便不同调用方直接读取
        detail.put("sample", true);
        detail.put("boxCodes", boxCodes);
        detail.put("originalClaimCode", claimCode);
        detail.put("originalManifestCode", mdCode);
        return detail;
    }

    private void commitment(long caseId, String mandateCode, String plantCode, String plantName,
                            String kind, int slot, double capacity, double reserved) {
        db.insert("""
                INSERT INTO plant_commitments(code,case_id,mandate_code,plant_code,plant_name,kind,
                  slot_minutes,slot_label,process_minutes,finish_minutes,finish_label,
                  receive_capacity_kg,reserved_for_mandate_kg,allocated_kg,status)
                VALUES (?,?,?,?,?,?,?, ?,60,?, ?, ?, ?,0,'OFFERED')
                """, Codes.next("CN"), caseId, mandateCode, plantCode, plantName, kind,
                slot, label(slot), slot + 60, label(slot + 60),
                new BigDecimal(capacity), new BigDecimal(reserved));
    }

    private void vehicleReservation(long caseId, String vehicle, String orgCode, String driver,
                                   double cap, int tripNo) {
        db.insert("""
                INSERT INTO vehicle_capacity_reservations(case_id,vehicle_code,transporter_org_code,driver_name,
                  qualified,capacity_kg,reserved_kg,trip_no)
                VALUES (?,?,?,?,TRUE,?,?,?)
                """, caseId, vehicle, orgCode, driver, new BigDecimal(cap), new BigDecimal(cap), tripNo);
    }

    // ------------------------------------------------------------------
    // 查询：列表 / 详情 / 委托详情
    // ------------------------------------------------------------------

    public List<Map<String, Object>> listDelegations() {
        List<Map<String, Object>> rows = Views.list(db.list("""
                SELECT c.*,
                  (SELECT count(*) FROM delegation_packages p WHERE p.case_id=c.id) AS package_count,
                  (SELECT count(*) FROM delegation_packages p WHERE p.case_id=c.id
                     AND p.fulfillment_status='COMPLETED') AS completed_count,
                  (SELECT count(*) FROM sub_mandates s WHERE s.case_id=c.id) AS sub_count
                FROM delegation_cases c ORDER BY c.id DESC LIMIT 100
                """));
        for (Map<String, Object> c : rows) c.put("hospitalNextStep", hospitalNextStep(c));
        return rows;
    }

    public Map<String, Object> delegationDetail(String code) {
        Map<String, Object> c = Views.of(caseRow(code));
        long caseId = ((Number) c.get("id")).longValue();
        String mandateCode = (String) c.get("mandateCode");

        List<Map<String, Object>> packages = Views.list(db.list("""
                SELECT p.*, b.status AS box_status, b.custody_party, b.custody_user_name,
                       o.name AS custody_org_name
                FROM delegation_packages p
                LEFT JOIN boxes b ON b.code=p.box_code
                LEFT JOIN orgs o ON o.id=b.custody_org_id
                WHERE p.case_id=? ORDER BY p.seq, p.id
                """, caseId));
        c.put("packages", packages);

        c.put("commitments", Views.list(db.list(
                "SELECT * FROM plant_commitments WHERE case_id=? ORDER BY slot_minutes, id", caseId)));
        c.put("vehicleReservations", Views.list(db.list(
                "SELECT * FROM vehicle_capacity_reservations WHERE case_id=? ORDER BY id", caseId)));

        List<Map<String, Object>> subs = Views.list(db.list(
                "SELECT * FROM sub_mandates WHERE case_id=? ORDER BY seq, id", caseId));
        for (Map<String, Object> s : subs) attachSubExtras(s);
        c.put("subMandates", subs);

        c.put("claims", Views.list(db.list(
                "SELECT * FROM pickup_claims WHERE mandate_code=? ORDER BY id", mandateCode)));

        c.put("plans", computePlans(packages));
        c.put("planComparison", planComparison(computePlans(packages)));

        db.maybeOne("SELECT * FROM mandates WHERE code=?", mandateCode)
                .ifPresent(m -> c.put("mandate", Views.of(m)));

        // 未结范围：尚未取得有效完成回执的包件
        List<Map<String, Object>> unresolved = packages.stream()
                .filter(p -> !"COMPLETED".equals(p.get("fulfillmentStatus"))
                        || !hasValidReceipt((String) p.get("completionReceiptCode")))
                .toList();
        c.put("unresolvedPackages", unresolved);
        c.put("unresolvedBoxCodes", unresolved.stream().map(p -> (String) p.get("boxCode")).toList());
        c.put("totalPackageCount", packages.size());
        c.put("completedPackageCount", packages.size() - unresolved.size());
        c.put("allComplete", unresolved.isEmpty() && !packages.isEmpty());

        c.put("nextSteps", nextSteps(c, packages, subs));
        c.put("hospitalNextStep", hospitalNextStep(c));
        return c;
    }

    public Map<String, Object> mandateDetail(String mandateCode) {
        Map<String, Object> m = Views.of(db.one("SELECT * FROM mandates WHERE code=?", mandateCode));
        Optional<Map<String, Object>> c = db.maybeOne(
                "SELECT code FROM delegation_cases WHERE mandate_code=?", mandateCode);
        if (c.isPresent()) {
            m.put("delegation", delegationDetail((String) c.get().get("code")));
        }
        return m;
    }

    public List<Map<String, Object>> listSubMandates(String status) {
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            return Views.list(db.list("SELECT * FROM sub_mandates WHERE status=? ORDER BY id DESC", status));
        }
        return Views.list(db.list("SELECT * FROM sub_mandates ORDER BY id DESC LIMIT 200"));
    }

    public Map<String, Object> subDetail(String code) {
        Map<String, Object> s = Views.of(db.one("SELECT * FROM sub_mandates WHERE code=?", code));
        attachSubExtras(s);
        return s;
    }

    @SuppressWarnings("unchecked")
    private void attachSubExtras(Map<String, Object> s) {
        String code = (String) s.get("code");
        long id = ((Number) s.get("id")).longValue();
        List<String> boxCodes = (List<String>) s.getOrDefault("packageCodes", List.of());
        if (boxCodes == null) boxCodes = List.of();

        if (!boxCodes.isEmpty()) {
            String in = String.join(",", Collections.nCopies(boxCodes.size(), "?"));
            List<Map<String, Object>> pkgs = Views.list(db.list("""
                    SELECT p.box_code,p.weight_kg,p.fulfillment_status,p.final_plant_code,
                           p.completion_receipt_code,b.custody_party,b.status AS box_status,
                           o.name AS custody_org_name
                    FROM delegation_packages p LEFT JOIN boxes b ON b.code=p.box_code
                    LEFT JOIN orgs o ON o.id=b.custody_org_id
                    WHERE p.box_code IN (""" + in + ") ORDER BY p.seq", boxCodes.toArray()));
            s.put("packages", pkgs);
        } else {
            s.put("packages", List.of());
        }
        if (s.get("claimCode") != null) {
            db.maybeOne("SELECT * FROM pickup_claims WHERE code=?", s.get("claimCode"))
                    .ifPresent(cl -> s.put("claim", claimView(Views.of(cl))));
        }
        s.put("receipts", Views.list(db.list(
                "SELECT * FROM sub_mandate_receipts WHERE sub_mandate_code=? ORDER BY id", code)));
        s.put("availableTransitions", transitionsFor((String) s.get("status")));
    }

    private Map<String, Object> claimView(Map<String, Object> claim) {
        String code = (String) claim.get("code");
        List<Map<String, Object>> items = Views.list(db.list(
                "SELECT i.box_code,i.status AS item_status,p.fulfillment_status,"
                        + "b.custody_party,b.status AS box_status "
                        + "FROM pickup_claim_items i "
                        + "LEFT JOIN delegation_packages p ON p.box_code=i.box_code "
                        + "LEFT JOIN boxes b ON b.code=i.box_code "
                        + "WHERE i.claim_code=? ORDER BY i.id", code));
        claim.put("items", items);
        long active = items.stream().filter(i -> "ACTIVE".equals(i.get("itemStatus"))).count();
        long revoked = items.stream().filter(i -> "REVOKED".equals(i.get("itemStatus"))).count();
        long used = items.stream().filter(i -> "USED".equals(i.get("itemStatus"))).count();
        claim.put("activeItemCount", active);
        claim.put("revokedItemCount", revoked);
        claim.put("usedItemCount", used);
        claim.put("pickupAllowed", "ACTIVE".equals(claim.get("status")) && active > 0);
        return claim;
    }

    public Map<String, Object> claimDetail(String codeOrManifest) {
        Map<String, Object> claim = findClaim(codeOrManifest)
                .orElseThrow(() -> ApiException.notFound("PICKUP_CLAIM_NOT_FOUND",
                        "未找到领取清单/原交接单对应的领取授权: " + codeOrManifest));
        return claimView(Views.of(claim));
    }

    private Optional<Map<String, Object>> findClaim(String codeOrMd) {
        return db.maybeOne("SELECT * FROM pickup_claims WHERE code=?", codeOrMd)
                .or(() -> db.maybeOne("SELECT * FROM pickup_claims WHERE core_manifest_code=?", codeOrMd));
    }

    // ------------------------------------------------------------------
    // 计划计算：X 一车两趟 15:00  vs  X80+Y40 两车并发 13:00
    // ------------------------------------------------------------------

    public Map<String, Object> plansOf(String code) {
        Map<String, Object> c = caseRow(code);
        long caseId = ((Number) c.get("id")).longValue();
        List<Map<String, Object>> packages = Views.list(db.list(
                "SELECT box_code,weight_kg,seq FROM delegation_packages WHERE case_id=? ORDER BY seq,id", caseId));
        List<Map<String, Object>> plans = computePlans(packages);
        return Map.of("plans", plans, "comparison", planComparison(plans));
    }

    private record Slot(String plant, String plantName, int minutes, int cap, String vehicle) {}

    private List<Map<String, Object>> computePlans(List<Map<String, Object>> packages) {
        List<double[]> w = new ArrayList<>();
        for (Map<String, Object> p : packages) {
            w.add(new double[]{((Number) p.get("weightKg")).doubleValue()});
        }
        // 保持顺序的整箱集合
        List<String> codes = packages.stream().map(p -> (String) p.get("boxCode")).toList();
        double[] weights = packages.stream().mapToDouble(p -> ((Number) p.get("weightKg")).doubleValue()).toArray();

        Map<String, Object> xOnly = buildPlan(
                "X_ONLY", "只用原厂 X：一车两趟，12:00 / 14:00 两炉",
                List.of(new Slot("CL-X", "X", NOON, 80, "X-A1201"),
                        new Slot("CL-X", "X", TWO_PM, 80, "X-A1201")),
                codes, weights, false);

        Map<String, Object> split = buildPlan(
                "X_Y_SPLIT", "X 接 80kg + Y 接 40kg：两车 12:00 并发",
                List.of(new Slot("CL-X", "X", NOON, 80, "X-A1201"),
                        new Slot("CL-Y", "Y", NOON, 80, "X-A1202")),
                codes, weights, true);

        return List.of(xOnly, split);
    }

    private Map<String, Object> buildPlan(String id, String title, List<Slot> slots,
                                          List<String> codes, double[] weights, boolean multiPlant) {
        // 贪心：按包件顺序放入第一个还能容纳该整箱的窗口（整箱不可拆）
        @SuppressWarnings("unchecked")
        List<String>[] assign = new List[slots.size()];
        double[] used = new double[slots.size()];
        for (int i = 0; i < slots.size(); i++) assign[i] = new ArrayList<>();
        boolean feasible = true;
        List<String> unassigned = new ArrayList<>();

        for (int i = 0; i < codes.size(); i++) {
            double kg = weights[i];
            int chosen = -1;
            for (int s = 0; s < slots.size(); s++) {
                if (used[s] + kg <= slots.get(s).cap() + 1e-9) { chosen = s; break; }
            }
            if (chosen < 0) { feasible = false; unassigned.add(codes.get(i)); }
            else { assign[chosen].add(codes.get(i)); used[chosen] += kg; }
        }

        List<Map<String, Object>> specs = new ArrayList<>();
        Set<String> plants = new LinkedHashSet<>();
        Set<String> vehicles = new LinkedHashSet<>();
        int maxFinish = 0;
        int tripCount = 0;
        int seq = 1;
        for (int s = 0; s < slots.size(); s++) {
            if (assign[s].isEmpty()) continue;
            Slot slot = slots.get(s);
            tripCount++;
            plants.add(slot.plant());
            vehicles.add(slot.vehicle());
            int finish = slot.minutes() + 60;
            maxFinish = Math.max(maxFinish, finish);
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("seq", seq++);
            spec.put("plantCode", slot.plant());
            spec.put("plantShort", slot.plantName());
            spec.put("routeKind", "CL-Y".equals(slot.plant()) ? "DIVERSION_NEW_PLANT" : "ORIGINAL_BATCH");
            spec.put("boxCodes", assign[s]);
            spec.put("packageCount", assign[s].size());
            spec.put("totalKg", used[s]);
            spec.put("slotLabel", label(slot.minutes()));
            spec.put("slotMinutes", slot.minutes());
            spec.put("processMinutes", 60);
            spec.put("finishLabel", label(finish));
            spec.put("finishMinutes", finish);
            spec.put("vehicleCode", slot.vehicle());
            spec.put("tripNo", "X_ONLY".equals(id) ? tripCount : 1);
            specs.add(spec);
        }

        // 车辆占用
        Map<String, List<Map<String, Object>>> byVehicle = new LinkedHashMap<>();
        for (Map<String, Object> sp : specs) {
            byVehicle.computeIfAbsent((String) sp.get("vehicleCode"), k -> new ArrayList<>()).add(sp);
        }
        List<Map<String, Object>> vehicleOccupancy = new ArrayList<>();
        int maxConcurrent = 0;
        for (var e : byVehicle.entrySet()) {
            List<Map<String, Object>> trips = e.getValue();
            maxConcurrent = Math.max(maxConcurrent, trips.size() == 1 && multiPlant ? 2 : 1);
            vehicleOccupancy.add(Map.of(
                    "vehicleCode", e.getKey(),
                    "tripCount", trips.size(),
                    "loadsKg", trips.stream().map(t -> t.get("totalKg")).toList(),
                    "slots", trips.stream().map(t -> t.get("slotLabel")).toList()));
        }
        if (multiPlant) maxConcurrent = Math.min(2, vehicles.size());

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("id", id);
        plan.put("title", title);
        plan.put("feasible", feasible);
        plan.put("unassignedBoxCodes", unassigned);
        plan.put("meetsDeadline", feasible && maxFinish <= DEADLINE);
        plan.put("deadlineLabel", label(DEADLINE));
        plan.put("slackMinutes", DEADLINE - maxFinish);
        plan.put("receiverCount", plants.size());
        plan.put("plantCodes", new ArrayList<>(plants));
        plan.put("subMandateCount", specs.size());
        plan.put("batchCount", specs.size());
        plan.put("tripCount", tripCount);
        plan.put("vehiclesUsed", vehicles.size());
        plan.put("maxConcurrentVehicles", maxConcurrent);
        plan.put("independentAuthorizations", plants.size() > 1);
        plan.put("independentTransportAndSignoff", plants.size() > 1);
        plan.put("finalFinishMinutes", maxFinish);
        plan.put("finalFinishLabel", label(maxFinish));
        plan.put("vehicleOccupancy", vehicleOccupancy);
        plan.put("specs", specs);
        if ("X_ONLY".equals(id)) {
            plan.put("extraFurnaceWaits", 1);
            plan.put("completionVsEarliestMinutes", maxFinish - 780);
            plan.put("waitingSummary", "第 3 箱（40kg）需等 X 的 14:00 第二炉，比最早 13:00 完成晚 120 分钟；"
                    + "同一辆车跑两趟，接收关系不变，但要多等一炉。");
        } else {
            plan.put("extraFurnaceWaits", 0);
            plan.put("completionVsEarliestMinutes", 0);
            plan.put("waitingSummary", "X、Y 两车 12:00 并发，80kg 与 40kg 同时处理，13:00 全部完成，无额外等炉；"
                    + "但要为 Y 单独管理授权、车辆与签收。");
        }
        return plan;
    }

    private Map<String, Object> planComparison(List<Map<String, Object>> plans) {
        Map<String, Object> xOnly = plans.get(0);
        Map<String, Object> split = plans.get(1);
        Map<String, Object> cmp = new LinkedHashMap<>();
        cmp.put("xOnlyFinish", xOnly.get("finalFinishLabel"));       // 15:00
        cmp.put("splitFinish", split.get("finalFinishLabel"));       // 13:00
        cmp.put("earlierByMinutes",
                ((Number) xOnly.get("finalFinishMinutes")).intValue()
                        - ((Number) split.get("finalFinishMinutes")).intValue()); // 120
        cmp.put("xOnlyVehicles", xOnly.get("vehiclesUsed"));         // 1
        cmp.put("splitVehicles", split.get("vehiclesUsed"));         // 2
        cmp.put("xOnlyTrips", xOnly.get("tripCount"));               // 2
        cmp.put("splitConcurrent", split.get("maxConcurrentVehicles"));// 2
        cmp.put("xOnlyReceivers", xOnly.get("receiverCount"));       // 1
        cmp.put("splitReceivers", split.get("receiverCount"));       // 2
        cmp.put("xOnlySubMandates", xOnly.get("subMandateCount"));   // 2（同厂两批）
        cmp.put("splitSubMandates", split.get("subMandateCount"));   // 2（两厂分流）
        cmp.put("tradeoff", "X 原厂分批：只面对 X 一个接收方、接收/签收关系改动小，一辆车两趟，但最后一箱多等一炉、15:00 才完；"
                + "X+Y 分流：两车并发、13:00 更早全部完成，但产生两个独立子委托，要分别管理 Y 的授权、运输与签收，"
                + "且同一箱不能同时进两家领取清单。两条路线都满足 16:00 截止。");
        return cmp;
    }

    // ------------------------------------------------------------------
    // 子委托创建 / 计划落地
    // ------------------------------------------------------------------

    @Transactional
    public Map<String, Object> instantiatePlan(String code, String planId, Map<String, Object> body, AppUser user) {
        Map<String, Object> c = caseRow(code);
        String pid = planId == null ? "" : planId.trim().toUpperCase().replace('-', '_');
        String normalized = switch (pid) {
            case "X_ONLY", "X_TWO_TRIPS", "ORIGINAL_ONLY", "X", "ORIGINAL_PLANT_BATCHES" -> "X_ONLY";
            case "X_Y_SPLIT", "MULTI_PLANT", "SPLIT", "DIVERSIFY", "X_PLUS_Y", "XY" -> "X_Y_SPLIT";
            default -> throw ApiException.badRequest("UNKNOWN_PLAN",
                    "未知方案 " + planId + "，可选 X_ONLY（原厂一车两趟）或 X_Y_SPLIT（X+Y 两车并发）");
        };
        Map<String, Object> full = delegationDetail((String) c.get("code"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plans = (List<Map<String, Object>>) full.get("plans");
        Map<String, Object> plan = plans.stream().filter(p -> normalized.equals(p.get("id"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> specs = (List<Map<String, Object>>) plan.get("specs");

        List<String> created = new ArrayList<>();
        for (Map<String, Object> spec : specs) {
            @SuppressWarnings("unchecked")
            List<String> boxes = (List<String>) spec.get("boxCodes");
            Map<String, Object> b2 = new LinkedHashMap<>();
            b2.put("boxCodes", boxes);
            b2.put("plantCode", spec.get("plantCode"));
            b2.put("vehicleCode", spec.get("vehicleCode"));
            b2.put("slotLabel", spec.get("slotLabel"));
            b2.put("routeKind", spec.get("routeKind"));
            b2.put("tripNo", spec.get("tripNo"));
            b2.put("title", plan.get("id") + " 第 " + spec.get("seq") + " 批（"
                    + spec.get("plantShort") + " " + spec.get("slotLabel") + "）");
            Map<String, Object> sub = createSub((String) c.get("code"), b2, user);
            created.add((String) sub.get("code"));
        }
        Map<String, Object> result = delegationDetail((String) c.get("code"));
        result.put("createdSubMandateCodes", created);
        result.put("instantiatedPlan", normalized);
        return result;
    }

    @Transactional
    public Map<String, Object> createSub(String codeOrCase, Map<String, Object> body, AppUser user) {
        Map<String, Object> c = caseRow(codeOrCase);
        long caseId = ((Number) c.get("id")).longValue();
        String mandateCode = (String) c.get("mandate_code");

        List<String> boxes = strList(body, "boxCodes", "packageCodes", "boxes", "box_codes");
        if (boxes.isEmpty()) throw ApiException.badRequest("PACKAGES_REQUIRED", "子委托必须指定完整包件（箱）集合");
        // 校验：属于本案、完整未拆、且未被其他在途子委托占用
        List<Map<String, Object>> pkgs = new ArrayList<>();
        for (String bc : boxes) {
            Map<String, Object> p = db.maybeOne(
                    "SELECT * FROM delegation_packages WHERE case_id=? AND box_code=?", caseId, bc)
                    .orElseThrow(() -> ApiException.badRequest("BOX_NOT_IN_CASE",
                            "箱 " + bc + " 不属于本委托包件集合，或以抽象重量代替包件是不允许的"));
            pkgs.add(p);
            if (!Boolean.TRUE.equals(p.get("indivisible"))) {
                throw ApiException.badRequest("BOX_SPLIT_FORBIDDEN", "包件必须整箱办理，禁止开箱分装");
            }
        }
        double totalKg = pkgs.stream().mapToDouble(p -> ((Number) p.get("weight_kg")).doubleValue()).sum();
        int count = boxes.size();

        String plantCodeRaw = str(body, "plantCode", "plant", "receiverCode", "disposalPlantCode", "plantShort");
        if (plantCodeRaw == null) throw ApiException.badRequest("PLANT_REQUIRED", "必须指定接收处置厂（如 CL-X / CL-Y）");
        final String plantCode = plantCodeRaw.toUpperCase();
        Map<String, Object> plant = db.maybeOne("SELECT * FROM orgs WHERE code=? AND org_type='DISPOSAL'", plantCode)
                .orElseThrow(() -> ApiException.notFound("PLANT_NOT_FOUND", "未登记的处置厂: " + plantCode));
        ensureQualifiedPlant(plantCode);

        String vehicleCode = str(body, "vehicleCode", "vehicle", "plateNo", "plate");
        if (vehicleCode != null) {
            // 每辆车本趟为该委托保留 80kg：明确派车时，单个子委托（一趟）不得超过该趟载量；
            // 原厂一车两趟时，两趟分别建子委托，故每趟仍 ≤80。未派车的草稿不在此拦截。
            BigDecimal vehicleCap = decimal(body, "vehicleCapacityKg", "vehicleCapacity", "capacityKg");
            if (vehicleCap == null) {
                vehicleCap = db.maybeOne(
                                "SELECT capacity_kg FROM vehicle_capacity_reservations WHERE case_id=? AND vehicle_code=? ORDER BY id LIMIT 1",
                                caseId, vehicleCode)
                        .map(r -> (BigDecimal) r.get("capacity_kg"))
                        .orElse(new BigDecimal("80"));
            }
            if (totalKg > vehicleCap.doubleValue() + 1e-9) {
                throw ApiException.conflict("VEHICLE_CAPACITY_EXCEEDED",
                                "车辆 " + vehicleCode + " 本趟为该委托保留载量 " + vehicleCap + "kg，不能一趟装入 "
                                        + totalKg + "kg；完整箱不可拆，请按趟/分流安排（如 X 一车两趟或两车分流）")
                        .with("vehicleCode", vehicleCode).with("capacityKg", vehicleCap).with("requestedKg", totalKg)
                        .with("aliases", List.of("VEHICLE_OVERLOADED", "TRIP_CAPACITY_EXCEEDED"));
            }
        }
        String slotLabel = str(body, "slotLabel", "slot", "window", "at", "time");
        Integer slotMinutes = parseMinutes(body.get("slotMinutes"));
        if (slotMinutes == null && slotLabel != null) slotMinutes = parseMinutes(slotLabel);
        if (slotMinutes == null) slotMinutes = NOON;

        String routeKind = str(body, "routeKind", "kind");
        if (routeKind == null) routeKind = "CL-Y".equals(plantCode) ? "DIVERSION_NEW_PLANT" : "ORIGINAL_BATCH";
        int tripNo = body.get("tripNo") instanceof Number n ? n.intValue() : 1;

        String commitmentCode = str(body, "commitmentCode");
        if (commitmentCode == null) {
            Optional<Map<String, Object>> cm = db.maybeOne(
                    "SELECT code FROM plant_commitments WHERE case_id=? AND plant_code=? AND slot_minutes=?",
                    caseId, plantCode, slotMinutes);
            commitmentCode = cm.map(r -> (String) r.get("code")).orElse(null);
        }

        Long transportOrg = db.maybeOne("SELECT id FROM orgs WHERE code='YS-AJ'")
                .map(r -> ((Number) r.get("id")).longValue()).orElse(null);
        String creator = user == null ? "医院交接员" : user.displayName();

        String subCode = Codes.next("ZW");
        long id = db.insert("""
                INSERT INTO sub_mandates(code,case_id,parent_mandate_code,seq,title,route_kind,
                  plant_org_id,plant_code,plant_name,transporter_org_id,transporter_name,
                  vehicle_code,vehicle_capacity_kg,trip_no,commitment_code,
                  slot_minutes,slot_label,process_minutes,finish_minutes,finish_label,
                  package_codes,package_count,total_kg,status,created_by_name)
                VALUES (?,?,?,
                  COALESCE((SELECT max(seq) FROM sub_mandates WHERE case_id=?),0)+1,
                  ?,?,?,?,?,?, ?,?, 80,?, ?, ?,?,60,?, ?, ?::jsonb,?,?, 'DRAFT',?)
                """,
                subCode, caseId, mandateCode, caseId,
                str(body, "title"), routeKind,
                plant.get("id"), plantCode, plant.get("name"), transportOrg,
                "虚构市安捷医疗废物收运有限公司",
                vehicleCode, tripNo, commitmentCode,
                slotMinutes, label(slotMinutes), slotMinutes + 60, label(slotMinutes + 60),
                Jsonx.write(boxes), count, new BigDecimal(totalKg), creator);

        custody.event("MANDATE", mandateCode, "SUB_MANDATE_DRAFTED", "HOSPITAL", null,
                user == null ? null : user.orgId(), creator,
                "拟定子委托 " + subCode + " → " + plant.get("name") + "，完整包件 " + boxes
                        + "（" + count + " 件 / " + totalKg + "kg）；尚未发出，医院可撤销");
        return subDetail(subCode);
    }

    private void ensureQualifiedPlant(String plantCode) {
        List<Map<String, Object>> q = db.list("""
                SELECT status, valid_to FROM qualifications
                WHERE org_id=(SELECT id FROM orgs WHERE code=?) AND qual_name LIKE '危险废物%'
                """, plantCode);
        boolean valid = q.stream().anyMatch(r -> "VALID".equals(r.get("status")));
        if (!valid) {
            throw ApiException.conflict("PLANT_NOT_QUALIFIED",
                    "处置厂 " + plantCode + " 无有效危险废物经营资质，不能作为改委托接收方");
        }
    }

    // ------------------------------------------------------------------
    // 子委托状态流转：发出 / 确认 / 撤回 / 撤销 / 批准
    // ------------------------------------------------------------------

    @Transactional
    public Map<String, Object> issue(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        if (!"DRAFT".equals(s.get("status")) && !"REVOKED".equals(s.get("status"))) {
            throw ApiException.conflict("SUBMANDATE_NOT_DRAFT",
                    "子委托当前状态 " + s.get("status") + "，不能发出；仅拟定（DRAFT）状态可发出");
        }
        if ("REVOKED".equals(s.get("status"))) {
            throw ApiException.conflict("SUBMANDATE_REVOKED", "子委托已被医院撤销，不能发出；请重新拟定分流安排");
        }
        db.update("UPDATE sub_mandates SET status='ISSUED', issued_by_name=?, issued_at=now(), updated_at=now() WHERE id=?",
                actor(user), s.get("id"));
        custody.event("SUB_MANDATE", code, "SUB_MANDATE_ISSUED", "HOSPITAL", "PLANT",
                user == null ? null : user.orgId(), actor(user),
                "子委托 " + code + " 已发出，等待接收方确认接收承诺；新方确认前旧承诺继续有效");
        return subDetail(code);
    }

    @Transactional
    public Map<String, Object> confirm(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        if (!"ISSUED".equals(st) && !"PENDING_CONFIRM".equals(st) && !"DRAFT".equals(st)) {
            throw ApiException.conflict("SUBMANDATE_NOT_AWAITING_CONFIRM",
                    "子委托当前状态 " + st + "，不能确认接收");
        }
        // 允许 DRAFT 直接确认（部分调用方把“发出+确认”合并），但语义上记录为已确认
        String plantCode = (String) s.get("plant_code");
        String note = str(body, "note", "confirmNote");

        // 占用接收承诺容量（确认时才真正占用；旧承诺此时仍不动）
        String commitmentCode = (String) s.get("commitment_code");
        if (commitmentCode != null) {
            Map<String, Object> cm = db.one("SELECT * FROM plant_commitments WHERE code=? FOR UPDATE", commitmentCode);
            double cap = ((Number) cm.get("receive_capacity_kg")).doubleValue();
            double allocated = ((Number) cm.get("allocated_kg")).doubleValue();
            double need = ((Number) s.get("total_kg")).doubleValue();
            Double accept = decimal(body, "acceptedCapacityKg", "capacityKg") == null ? null
                    : decimal(body, "acceptedCapacityKg", "capacityKg").doubleValue();
            if (accept != null) need = Math.min(need, accept);
            if (allocated + need > cap + 1e-9) {
                throw ApiException.conflict("COMMITMENT_CAPACITY_EXCEEDED",
                        plantCode + " " + cm.get("slot_label") + " 窗口能力 " + cap + "kg，已承诺 "
                                + allocated + "kg，无法再确认 " + need + "kg（不能把整箱拆成抽象重量）")
                        .with("capacityKg", cap).with("allocatedKg", allocated).with("requestedKg", need);
            }
            db.update("UPDATE plant_commitments SET allocated_kg=allocated_kg+?, status='CONFIRMED' WHERE id=?",
                    new BigDecimal(need), cm.get("id"));
        }

        db.update("""
                UPDATE sub_mandates SET status='CONFIRMED', confirmed_by_name=?, confirmed_at=now(),
                  confirm_note=?, updated_at=now() WHERE id=?
                """, actor(user), note, s.get("id"));
        custody.event("SUB_MANDATE", code, "RECEIVER_CONFIRMED", "PLANT", "PLANT",
                user == null ? null : user.orgId(), actor(user),
                "接收方 " + plantCode + " 确认 " + s.get("total_kg") + "kg / " + s.get("package_count")
                        + " 个完整包件的接收承诺（窗口 " + s.get("slot_label") + " 前到厂）；"
                        + "注意：改委托尚未批准，旧承诺与旧领取权仍然有效");
        return subDetail(code);
    }

    /** 接收方确认后撤回：释放其承诺占用；若尚未批准，旧承诺/旧领取权从未消失。 */
    @Transactional
    public Map<String, Object> withdraw(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        String reason = str(body, "reason", "note");
        if (List.of("WITHDRAWN", "REVOKED", "CANCELLED").contains(st)) {
            throw ApiException.conflict("SUBMANDATE_ALREADY_CLOSED", "子委托已处于 " + st + "，不能重复撤回/撤销");
        }
        boolean wasConfirmed = "CONFIRMED".equals(st) || "APPROVED".equals(st);

        // 释放承诺占用
        releaseCommitment(s);

        // 若已批准并生成领取清单，撤回同时作废该清单及其 ACTIVE 明细
        if (s.get("claim_code") != null) {
            revokeClaim((String) s.get("claim_code"), "接收方撤回确认：" + reason, false);
        }
        // 解除包件对该子委托的占用
        db.update("""
                UPDATE delegation_packages SET active_sub_mandate_code=NULL, updated_at=now()
                WHERE active_sub_mandate_code=?
                """, code);

        db.update("""
                UPDATE sub_mandates SET status='WITHDRAWN', withdraw_reason=?, claim_code=NULL, updated_at=now()
                WHERE id=?
                """, reason, s.get("id"));
        custody.event("SUB_MANDATE", code, "RECEIVER_WITHDRAWN", "PLANT", "PLANT",
                user == null ? null : user.orgId(), actor(user),
                "接收方 " + s.get("plant_code") + " 在确认后撤回（原因：" + reason + "）；其窗口承诺占用已释放。"
                        + (wasConfirmed && "APPROVED".equals(st)
                                ? "改委托曾被批准，其领取清单已作废，相关包件需重新委托。"
                                : "改委托尚未批准，原厂旧承诺/旧领取权始终保留，包件仍在医院原安排下。"));
        recomputeCase(((Number) s.get("case_id")).longValue());
        return subDetail(code);
    }

    /** 医院撤销“尚未发出”的子委托：仅 DRAFT 可无责撤销。 */
    @Transactional
    public Map<String, Object> revoke(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        String reason = str(body, "reason", "note");
        if ("DRAFT".equals(st)) {
            db.update("UPDATE sub_mandates SET status='REVOKED', revoked_reason=?, updated_at=now() WHERE id=?",
                    reason, s.get("id"));
            custody.event("SUB_MANDATE", code, "HOSPITAL_REVOKED_DRAFT", "HOSPITAL", null,
                    user == null ? null : user.orgId(), actor(user),
                    "医院撤销尚未发出的子委托 " + code + "（原因：" + reason + "）；从未对外发出，无新领取权产生，"
                            + "包件仍在原委托集合内，可重新安排");
            recomputeCase(((Number) s.get("case_id")).longValue());
            return subDetail(code);
        }
        ApiException ex = ApiException.conflict("SUBMANDATE_ALREADY_SENT",
                "子委托当前状态 " + st + "，已发出/确认，不能按“撤销尚未发出的子委托”处理；"
                        + "若接收方已确认请由接收方撤回(withdraw)，或走改委托批准/现场交接");
        ex.with("aliases", List.of("ONLY_DRAFT_CAN_REVOKE", "REVOKE_DRAFT_ONLY", "SUBMANDATE_NOT_DRAFT"));
        throw ex;
    }

    /**
     * 改委托批准（关键并发/边界路径）。
     * 单事务内：锁子委托 → 按箱排序锁包件与真实箱行 → 原子核对每箱仍未装运且未装车、无其他有效领取权
     * → 撤销旧 ACTIVE 领取明细/清单 → 换发新 ACTIVE 领取清单。
     */
    @Transactional
    public Map<String, Object> approve(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        if ("APPROVED".equals(st)) return subDetail(code); // 幂等
        if (!"CONFIRMED".equals(st)) {
            throw ApiException.conflict("RECEIVER_NOT_CONFIRMED",
                    "改委托批准前，新接收方必须先确认接收承诺；当前子委托状态 " + st
                            + "。新接收方确认前旧承诺不得消失，也不能批准切换领取权");
        }
        long caseId = ((Number) s.get("case_id")).longValue();
        String mandateCode = (String) s.get("parent_mandate_code");
        List<String> boxes = new ArrayList<>(packageCodesOf(s));
        if (boxes.isEmpty()) boxes = new ArrayList<>(strList(body, "boxCodes", "packages"));
        boxes.sort(String::compareTo);

        String supersedeClaim = str(body, "supersedeClaimCode", "oldClaimCode", "originalClaimCode", "claimCode");

        // 1) 逐箱加锁并核对“仍未装运 / 未装车 / 无其他在效子委托”
        for (String bc : boxes) {
            Map<String, Object> box = db.one("SELECT * FROM boxes WHERE code=? FOR UPDATE", bc);
            Map<String, Object> pkg = db.maybeOne(
                    "SELECT * FROM delegation_packages WHERE case_id=? AND box_code=?", caseId, bc)
                    .orElseThrow(() -> ApiException.badRequest("BOX_NOT_IN_CASE", "箱 " + bc + " 不在本委托集合"));

            String ff = (String) pkg.get("fulfillment_status");
            if ("LOADED".equals(ff)) {
                throw ApiException.conflict("ONSITE_HANDOVER_REQUIRED",
                        "箱 " + bc + " 已装上原车辆（LOADED），不能远程改成“仍在医院/未装运”；"
                                + "必须先办理明确的现场交接（现场卸回医院或原车→新车现场转交）后才能改委托")
                        .with("primaryCode", "PACKAGE_LOADED_ON_VEHICLE")
                        .with("aliases", List.of("PACKAGE_ALREADY_LOADED", "LOADED_BOX_REQUIRES_ONSITE_HANDOVER"))
                        .with("boxCode", bc);
            }
            if (!"PENDING_UNSHIPPED".equals(ff)) {
                throw ApiException.conflict("PACKAGES_NOT_UNSHIPPED",
                        "箱 " + bc + " 当前办理状态 " + ff + "，已装运/接收/完成，不能纳入远程改委托；"
                                + "已实接或完成的包件保留其真实去向")
                        .with("primaryCode", "PACKAGE_ALREADY_SHIPPED")
                        .with("aliases", List.of("BOX_ALREADY_SHIPPED", "PACKAGE_ALREADY_HANDLED"))
                        .with("boxCode", bc).with("fulfillmentStatus", ff);
            }
            if (!"SEALED".equals(box.get("status")) || !"HOSPITAL".equals(box.get("custody_party"))) {
                Object orgId = box.get("custody_org_id");
                String orgName = orgId == null ? null : db.maybeOne("SELECT name FROM orgs WHERE id=?", orgId)
                        .map(r -> (String) r.get("name")).orElse(null);
                throw ApiException.conflict("PACKAGES_NOT_UNSHIPPED",
                        "箱 " + bc + " 实物状态 " + box.get("status") + " / 保管方 " + box.get("custody_party")
                                + (orgName != null ? "（" + orgName + "）" : "") + "，不满足“仍在医院未装运”，批准被原子驳回")
                        .with("boxCode", bc).with("boxStatus", box.get("status"))
                        .with("currentCustodian", orgName);
            }
            // 说明：若该箱此前已有 APPROVED 但尚未取件的子委托，本次批准会在下面第 2 步原子撤销其 ACTIVE
            // 领取明细并换发新清单——这正是“改委托批准即撤旧领取权”。已取件/在途/厂内状态已由上面的
            // fulfillment 与 box 实物状态检查拦截，因此这里不再用 active_sub 硬冲突阻断合法接替。
        }

        // 若指定要接替的旧清单，校验确实存在且覆盖这些箱
        if (supersedeClaim != null) {
            final String requestedSupersede = supersedeClaim;
            Map<String, Object> old = findClaim(requestedSupersede)
                    .orElseThrow(() -> ApiException.notFound("OLD_CLAIM_NOT_FOUND",
                            "指定接替的旧领取清单不存在: " + requestedSupersede));
            supersedeClaim = (String) old.get("code");
        }

        // 2) 撤销这些箱当前所有 ACTIVE 领取明细（旧领取权限已撤），并归整清单头状态
        Set<String> affectedClaimCodes = new HashSet<>();
        for (String bc : boxes) {
            List<Map<String, Object>> items = db.list(
                    "SELECT * FROM pickup_claim_items WHERE box_code=? AND status='ACTIVE' FOR UPDATE", bc);
            for (Map<String, Object> it : items) {
                db.update("UPDATE pickup_claim_items SET status='REVOKED' WHERE id=?", it.get("id"));
                affectedClaimCodes.add((String) it.get("claim_code"));
            }
        }
        for (String cc : affectedClaimCodes) {
            refreshClaimHeader(cc, "改委托批准：旧领取权限原子撤销，由子委托 " + code + " 接替");
        }

        // 3) 换发新领取清单 + ACTIVE 明细（部分唯一索引兜底双领）
        String claimCode = Codes.next("LQ");
        try {
            db.insert("""
                    INSERT INTO pickup_claims(code,sub_mandate_code,mandate_code,transporter_org_id,transporter_name,
                      driver_name,vehicle_code,plant_code,list_label,package_codes,status,issued_by_name)
                    VALUES (?,?,?,?,?, ?,?,?,?,?::jsonb,'ACTIVE',?)
                    """, claimCode, code, mandateCode,
                    s.get("transporter_org_id"), s.get("transporter_name"),
                    driverForVehicle((String) s.get("vehicle_code")),
                    s.get("vehicle_code"), s.get("plant_code"),
                    s.get("plant_code") + " 子委托领取清单 " + code,
                    Jsonx.write(boxes), actor(user));
            for (String bc : boxes) {
                db.insert("INSERT INTO pickup_claim_items(claim_code,box_code,status) VALUES (?,?, 'ACTIVE')",
                        claimCode, bc);
            }
        } catch (DuplicateKeyException dk) {
            throw ApiException.conflict("DOUBLE_PICKUP_CLAIM",
                    "并发冲突：某箱仍存在另一张 ACTIVE 领取清单，部分唯一索引阻止同一包件被两车同时领取")
                    .with("aliases", List.of("DOUBLE_CLAIM_CONFLICT", "BOX_ALREADY_CLAIMED"));
        }

        // 4) 更新子委托与包件占用
        db.update("""
                UPDATE sub_mandates SET status='APPROVED', claim_code=?, superseded_claim_code=?,
                  approved_by_name=?, approved_at=now(), approval_note=?, updated_at=now() WHERE id=?
                """, claimCode, supersedeClaim, actor(user), str(body, "note", "approvalNote"), s.get("id"));
        for (String bc : boxes) {
            db.update("""
                    UPDATE delegation_packages SET active_sub_mandate_code=?, updated_at=now()
                    WHERE case_id=? AND box_code=?
                    """, code, caseId, bc);
        }

        custody.event("SUB_MANDATE", code, "REDELEGATION_APPROVED", "HOSPITAL", "TRANSPORTER",
                user == null ? null : user.orgId(), actor(user),
                "改委托批准：原子核对 " + boxes + " 仍在医院未装运，撤销旧领取权 "
                        + (supersedeClaim == null ? "(所有相关 ACTIVE 清单)" : supersedeClaim)
                        + "，换发新清单 " + claimCode + "（车 " + s.get("vehicle_code") + " → 厂 "
                        + s.get("plant_code") + "）。同一箱不会同时出现在两家可领取清单。");
        for (String bc : boxes) {
            custody.event("BOX", bc, "PICKUP_AUTHORITY_SWAPPED", "HOSPITAL", "HOSPITAL",
                    user == null ? null : user.orgId(), actor(user),
                    "领取授权切换：旧清单权限已撤，新清单 " + claimCode + "（" + s.get("plant_code") + "）生效；实物仍在医院，保管未转移");
        }
        recomputeCase(caseId);
        Map<String, Object> out = subDetail(code);
        out.put("delegation", delegationDetail(mandateCode));
        return out;
    }

    private String driverForVehicle(String plate) {
        if (plate == null) return null;
        return db.maybeOne("SELECT driver_name FROM vehicles WHERE plate_no=?", plate)
                .map(r -> (String) r.get("driver_name")).orElse(null);
    }

    private void refreshClaimHeader(String claimCode, String revokeReason) {
        List<Map<String, Object>> items = db.list(
                "SELECT status, count(*) AS n FROM pickup_claim_items WHERE claim_code=? GROUP BY status", claimCode);
        long active = 0, used = 0, revoked = 0;
        for (Map<String, Object> r : items) {
            long n = ((Number) r.get("n")).longValue();
            switch ((String) r.get("status")) {
                case "ACTIVE" -> active += n;
                case "USED" -> used += n;
                case "REVOKED" -> revoked += n;
            }
        }
        String header;
        if (active > 0) header = "ACTIVE";
        else if (used > 0 && revoked > 0) header = "PARTIALLY_USED_REVOKED";
        else if (used > 0) header = "USED";
        else header = "REVOKED";
        if ("REVOKED".equals(header) || "PARTIALLY_USED_REVOKED".equals(header)) {
            db.update("UPDATE pickup_claims SET status=?, revoked_at=COALESCE(revoked_at,now()), revoke_reason=? WHERE code=?",
                    header, revokeReason, claimCode);
        } else {
            db.update("UPDATE pickup_claims SET status=? WHERE code=?", header, claimCode);
        }
    }

    private void revokeClaim(String claimCode, String reason, boolean allItems) {
        if (allItems) {
            db.update("UPDATE pickup_claim_items SET status='REVOKED' WHERE claim_code=? AND status='ACTIVE'", claimCode);
        }
        refreshClaimHeader(claimCode, reason);
    }

    private void releaseCommitment(Map<String, Object> sub) {
        String cc = (String) sub.get("commitment_code");
        if (cc == null) return;
        double need = ((Number) sub.get("total_kg")).doubleValue();
        db.update("""
                UPDATE plant_commitments SET allocated_kg=GREATEST(0, allocated_kg-?),
                  status=CASE WHEN allocated_kg-? <= 0 THEN 'OFFERED' ELSE 'CONFIRMED' END
                WHERE code=?
                """, new BigDecimal(need), new BigDecimal(need), cc);
    }

    // ------------------------------------------------------------------
    // 领取清单：核验 / 扫码 / 装车 / 交车
    // ------------------------------------------------------------------

    /** 权威核验：旧司机持原清单到场 → 若该箱授权已撤，抛 409。 */
    @Transactional
    public Map<String, Object> verifyClaim(String codeOrMd, Map<String, Object> body, AppUser user) {
        Map<String, Object> claim = findClaim(codeOrMd)
                .orElseThrow(() -> ApiException.notFound("PICKUP_CLAIM_NOT_FOUND", "领取清单不存在: " + codeOrMd));
        String claimCode = (String) claim.get("code");
        Map<String, Object> view = claimView(Views.of(claim));
        List<String> checkBoxes = strList(body == null ? Map.of() : body, "boxCodes", "boxes");
        if (checkBoxes.isEmpty() && body != null && str(body, "boxCode", "scanCode") != null) {
            checkBoxes = List.of(str(body, "boxCode", "scanCode"));
        }
        // 若清单头已作废且没有指定箱，直接按整体拒绝（但给出每箱状态）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) view.get("items");
        List<String> targets = checkBoxes.isEmpty()
                ? items.stream().map(i -> (String) i.get("boxCode")).toList()
                : checkBoxes;

        List<Map<String, Object>> boxResults = new ArrayList<>();
        boolean anyRevoked = false;
        for (String bc : targets) {
            Map<String, Object> item = db.maybeOne(
                    "SELECT * FROM pickup_claim_items WHERE claim_code=? AND box_code=?", claimCode, bc).orElse(null);
            String itemStatus = item == null ? "NOT_ON_LIST" : (String) item.get("status");
            Map<String, Object> br = new LinkedHashMap<>();
            br.put("boxCode", bc);
            br.put("itemStatus", itemStatus);
            boolean allowed = "ACTIVE".equals(itemStatus);
            br.put("pickupAllowed", allowed);
            if ("REVOKED".equals(itemStatus)) {
                anyRevoked = true;
                Map<String, Object> nowClaim = db.maybeOne("""
                        SELECT c.code,c.sub_mandate_code,c.plant_code FROM pickup_claim_items i
                        JOIN pickup_claims c ON c.code=i.claim_code
                        WHERE i.box_code=? AND i.status='ACTIVE'
                        """, bc).orElse(null);
                br.put("currentValidClaim", nowClaim == null ? null : Views.of(nowClaim));
                br.put("reason", "该箱在改委托批准时已从本清单撤销领取授权");
            }
            boxResults.add(br);
        }
        view.put("boxResults", boxResults);

        boolean strict = body == null || !Boolean.FALSE.equals(body.get("strict"));
        if (anyRevoked && strict) {
            ApiException ex = ApiException.conflict("PICKUP_CLAIM_REVOKED",
                    "原清单 " + claimCode + "（" + str(claim, "core_manifest_code") + "）中相关包件的领取授权"
                            + "已在改委托批准时原子撤销；旧司机不能再凭原清单取这些箱。请按当前有效领取清单/下一步责任办理。");
            ex.with("aliases", List.of("CLAIM_REVOKED", "OLD_CLAIM_REVOKED", "OLD_LIST_REVOKED",
                    "DRIVER_AUTHORIZATION_REVOKED", "MANIFEST_CANCELLED"));
            ex.with("claim", view);
            ex.with("boxResults", boxResults);
            throw ex;
        }
        view.put("verified", !anyRevoked);
        return view;
    }

    @Transactional
    public Map<String, Object> scanClaim(String codeOrMd, String scanCode, AppUser user) {
        Map<String, Object> claim = findClaim(codeOrMd)
                .orElseThrow(() -> ApiException.notFound("PICKUP_CLAIM_NOT_FOUND", "领取清单不存在: " + codeOrMd));
        String claimCode = (String) claim.get("code");
        String boxCode = normalizeBox(scanCode);
        Map<String, Object> item = db.maybeOne(
                "SELECT * FROM pickup_claim_items WHERE claim_code=? AND box_code=?", claimCode, boxCode)
                .orElseThrow(() -> ApiException.notFound("BOX_NOT_ON_CLAIM",
                        "箱 " + boxCode + " 不在领取清单 " + claimCode + " 上"));
        if ("REVOKED".equals(item.get("status"))) {
            throw ApiException.conflict("PICKUP_CLAIM_REVOKED",
                    "箱 " + boxCode + " 在清单 " + claimCode + " 上的领取授权已撤销，不能由旧清单领取")
                    .with("aliases", List.of("CLAIM_REVOKED", "OLD_CLAIM_REVOKED"))
                    .with("boxCode", boxCode);
        }
        if ("USED".equals(item.get("status"))) {
            throw ApiException.conflict("CLAIM_ITEM_USED", "箱 " + boxCode + " 已凭本清单交车，不能重复领取");
        }
        return Map.of("ok", true, "claimCode", claimCode, "boxCode", boxCode, "itemStatus", item.get("status"));
    }

    @Transactional
    public Map<String, Object> loadClaim(String codeOrMd, Map<String, Object> body, AppUser user) {
        Map<String, Object> claim = findClaim(codeOrMd)
                .orElseThrow(() -> ApiException.notFound("PICKUP_CLAIM_NOT_FOUND", "领取清单不存在: " + codeOrMd));
        if (!"ACTIVE".equals(claim.get("status"))) {
            throw ApiException.conflict("PICKUP_CLAIM_NOT_ACTIVE", "清单状态 " + claim.get("status") + "，不能装车");
        }
        String claimCode = (String) claim.get("code");
        List<String> boxes = strList(body, "boxCodes", "boxes");
        if (boxes.isEmpty()) boxes = ((List<?>) Views.of(claim).getOrDefault("packageCodes", List.of()))
                .stream().map(Object::toString).toList();
        for (String bc0 : boxes) {
            String bc = normalizeBox(bc0);
            Map<String, Object> item = requireActiveItem(claimCode, bc);
            long caseId = caseIdOfClaim(claim);
            db.update("UPDATE delegation_packages SET fulfillment_status='LOADED', loaded_claim_code=?, updated_at=now() "
                    + "WHERE case_id=? AND box_code=?", claimCode, caseId, bc);
            custody.event("BOX", bc, "PACKAGE_LOADED", "HOSPITAL", "TRANSPORTER",
                    user == null ? null : user.orgId(), actor(user),
                    "包件已装上 " + claim.get("vehicle_code") + "（清单 " + claimCode + "）；"
                            + "注意：已装车部分不能远程改回‘仍在医院’，变更须走现场交接");
        }
        return claimDetail(claimCode);
    }

    /** 医院确认凭有效领取清单交车：真实保管 HOSPITAL→TRANSPORTER。 */
    @Transactional
    public Map<String, Object> handoverClaim(String codeOrMd, Map<String, Object> body, AppUser user) {
        Map<String, Object> claim = findClaim(codeOrMd)
                .orElseThrow(() -> ApiException.notFound("PICKUP_CLAIM_NOT_FOUND", "领取清单不存在: " + codeOrMd));
        String claimCode = (String) claim.get("code");
        if (!"ACTIVE".equals(claim.get("status")) && !"PARTIALLY_USED".equals(claim.get("status"))) {
            // 允许 PARTIALLY_USED_REVOKED? 不允许对已撤箱交车；下面逐箱拦截
        }
        @SuppressWarnings("unchecked")
        List<String> all = (List<String>) Views.of(claim).getOrDefault("packageCodes", List.of());
        List<String> boxes = strList(body == null ? Map.of() : body, "boxCodes", "boxes");
        if (boxes.isEmpty()) boxes = all;

        for (String bc0 : boxes) {
            String bc = normalizeBox(bc0);
            Map<String, Object> item = db.maybeOne(
                    "SELECT * FROM pickup_claim_items WHERE claim_code=? AND box_code=? FOR UPDATE", claimCode, bc)
                    .orElseThrow(() -> ApiException.notFound("BOX_NOT_ON_CLAIM", "箱 " + bc + " 不在清单 " + claimCode));
            if ("REVOKED".equals(item.get("status"))) {
                throw ApiException.conflict("PICKUP_CLAIM_REVOKED",
                        "箱 " + bc + " 的领取授权已撤销，不能凭旧/原清单交车；请按当前有效清单办理")
                        .with("aliases", List.of("OLD_CLAIM_REVOKED", "CLAIM_REVOKED")).with("boxCode", bc);
            }
            if ("USED".equals(item.get("status"))) continue;

            Map<String, Object> box = db.one("SELECT * FROM boxes WHERE code=? FOR UPDATE", bc);
            if (!"SEALED".equals(box.get("status"))) {
                throw ApiException.conflict("BOX_ALREADY_HANDED",
                        "箱 " + bc + " 状态 " + box.get("status") + "，已发生保管转移，不能重复交车");
            }
            Long orgId = claim.get("transporter_org_id") == null ? null
                    : ((Number) claim.get("transporter_org_id")).longValue();
            db.update("""
                    UPDATE boxes SET status='IN_TRANSIT', version=version+1,
                      custody_party='TRANSPORTER', custody_org_id=?, custody_user_name=? WHERE code=?
                    """, orgId, claim.get("driver_name"), bc);
            db.update("UPDATE pickup_claim_items SET status='USED' WHERE id=?", item.get("id"));
            long caseId = caseIdOfClaim(claim);
            db.update("""
                    UPDATE delegation_packages SET fulfillment_status='SHIPPED', updated_at=now()
                    WHERE case_id=? AND box_code=?
                    """, caseId, bc);
            custody.event("BOX", bc, "CUSTODY_HANDOVER", "HOSPITAL", "TRANSPORTER", orgId,
                    (String) claim.get("driver_name"),
                    "医院确认凭子委托领取清单 " + claimCode + " 交车，车 " + claim.get("vehicle_code")
                            + "；保管责任转移收运方");
        }
        db.update("UPDATE pickup_claims SET used_at=now() WHERE code=?", claimCode);
        refreshClaimHeader(claimCode, null);
        // 子委托进入在途
        if (claim.get("sub_mandate_code") != null) {
            db.update("UPDATE sub_mandates SET status='IN_TRANSIT', updated_at=now() WHERE code=? AND status='APPROVED'",
                    claim.get("sub_mandate_code"));
        }
        return claimDetail(claimCode);
    }

    private Map<String, Object> requireActiveItem(String claimCode, String boxCode) {
        Map<String, Object> item = db.maybeOne(
                "SELECT * FROM pickup_claim_items WHERE claim_code=? AND box_code=?", claimCode, boxCode)
                .orElseThrow(() -> ApiException.notFound("BOX_NOT_ON_CLAIM", "箱 " + boxCode + " 不在清单 " + claimCode));
        if (!"ACTIVE".equals(item.get("status"))) {
            throw ApiException.conflict("CLAIM_ITEM_NOT_ACTIVE",
                    "箱 " + boxCode + " 在清单上的状态为 " + item.get("status") + "，不可装车");
        }
        return item;
    }

    private long caseIdOfClaim(Map<String, Object> claim) {
        if (claim.get("sub_mandate_code") != null) {
            return ((Number) db.one("SELECT case_id FROM sub_mandates WHERE code=?",
                    claim.get("sub_mandate_code")).get("case_id")).longValue();
        }
        String mc = (String) claim.get("mandate_code");
        return ((Number) db.one("SELECT id FROM delegation_cases WHERE mandate_code=?", mc).get("id")).longValue();
    }

    private String normalizeBox(String scanCode) {
        if (scanCode == null) throw ApiException.badRequest("BOX_REQUIRED", "缺少箱号/箱QR");
        String s = scanCode.trim().toUpperCase();
        if (s.contains("#R")) s = s.split("#R")[0];
        return s;
    }

    // ------------------------------------------------------------------
    // 已装车部分的明确现场交接（唯一能解除 LOADED 的路径，留痕）
    // ------------------------------------------------------------------

    @Transactional
    public Map<String, Object> onsiteHandover(String caseCode, Map<String, Object> body, AppUser user) {
        Map<String, Object> c = caseRow(caseCode);
        long caseId = ((Number) c.get("id")).longValue();
        List<String> boxes = strList(body, "boxCodes", "boxes");
        if (boxes.isEmpty()) throw ApiException.badRequest("BOXES_REQUIRED", "请指定现场交接的已装车包件");
        String mode = str(body, "mode", "type", "handoverType");
        if (mode == null) mode = "RETURN_TO_HOSPITAL";
        mode = mode.toUpperCase();
        String note = str(body, "note", "reason");

        for (String bc0 : boxes) {
            String bc = normalizeBox(bc0);
            Map<String, Object> pkg = db.maybeOne(
                    "SELECT * FROM delegation_packages WHERE case_id=? AND box_code=? FOR UPDATE", caseId, bc)
                    .orElseThrow(() -> ApiException.notFound("BOX_NOT_IN_CASE", "箱 " + bc + " 不在本委托集合"));
            if (!"LOADED".equals(pkg.get("fulfillment_status"))) {
                throw ApiException.conflict("BOX_NOT_LOADED",
                        "箱 " + bc + " 当前状态 " + pkg.get("fulfillment_status") + "，并非已装车；无需走装车现场交接");
            }
            String fromClaim = (String) pkg.get("loaded_claim_code");

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("at", "now");
            record.put("mode", mode);
            record.put("fromClaimCode", fromClaim);
            record.put("byName", actor(user));
            record.put("note", note);

            if (mode.contains("DIRECT") || mode.contains("CARRIER_TO_CARRIER") || mode.contains("TO_NEW")) {
                // 原车 → 新车/新接收方现场直接转交：真实保管链连续记录，不允许远程抹掉“已装车”事实
                String toClaim = str(body, "toClaimCode", "newClaimCode");
                record.put("toClaimCode", toClaim);
                db.update("UPDATE delegation_packages SET fulfillment_status='SHIPPED', loaded_claim_code=?, "
                        + "onsite_handovers = onsite_handovers || ?::jsonb, updated_at=now() WHERE id=?",
                        toClaim, Jsonx.write(List.of(record)), pkg.get("id"));
                custody.event("BOX", bc, "ONSITE_CARRIER_HANDOVER", "TRANSPORTER", "TRANSPORTER",
                        user == null ? null : user.orgId(), actor(user),
                        "已装车包件现场由原车/原收运方向新收运方直接交接（" + fromClaim + " → " + toClaim
                                + "），现场记录留痕；不经过远程‘改回在医院’。" + (note == null ? "" : note));
            } else {
                // 现场卸回医院：唯一合法的 LOADED → PENDING_UNSHIPPED 路径，必须留下现场交接记录
                db.update("""
                        UPDATE delegation_packages SET fulfillment_status='PENDING_UNSHIPPED', loaded_claim_code=NULL,
                          onsite_handovers = onsite_handovers || ?::jsonb, updated_at=now() WHERE id=?
                        """, Jsonx.write(List.of(record)), pkg.get("id"));
                custody.event("BOX", bc, "ONSITE_UNLOAD_RETURN", "TRANSPORTER", "HOSPITAL",
                        user == null ? null : user.orgId(), actor(user),
                        "已装车包件履行明确现场交接后卸回医院（原装车清单 " + fromClaim
                                + "），留痕；此后它才重新属于‘仍在医院未装运’，可进入改委托批准。"
                                + (note == null ? "" : " 备注：" + note));
            }
        }
        return delegationDetail((String) c.get("code"));
    }

    // ------------------------------------------------------------------
    // 子委托：接收 → 待处置 → 完成（有效完成回执）
    // ------------------------------------------------------------------

    @Transactional
    public Map<String, Object> receive(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        if (!List.of("APPROVED", "IN_TRANSIT").contains(st)) {
            throw ApiException.conflict("SUBMANDATE_NOT_INBOUND",
                    "子委托状态 " + st + "，只有已批准/在途的子委托可由处置厂接收");
        }
        long caseId = ((Number) s.get("case_id")).longValue();
        List<String> boxes = packageCodesOf(s);
        Long plantOrg = s.get("plant_org_id") == null ? user == null ? null : user.orgId()
                : ((Number) s.get("plant_org_id")).longValue();

        for (String bc : boxes) {
            db.update("UPDATE boxes SET custody_party='PLANT', custody_org_id=?, custody_user_name=?, status='PLANT_RECEIVED' "
                    + "WHERE code=?", plantOrg, actor(user), bc);
            db.update("UPDATE delegation_packages SET fulfillment_status='RECEIVED', final_plant_code=?, updated_at=now() "
                    + "WHERE case_id=? AND box_code=?", s.get("plant_code"), caseId, bc);
            custody.event("BOX", bc, "PLANT_INTAKE", "TRANSPORTER", "PLANT", plantOrg, actor(user),
                    "子委托 " + code + " 由 " + s.get("plant_code") + " 实际接收；真实去向保留为该厂");
        }
        // 接收后进入“待处置”
        db.update("UPDATE sub_mandates SET status='RECEIVED', received_by_name=?, received_at=now(), updated_at=now() WHERE id=?",
                actor(user), s.get("id"));
        if (Boolean.TRUE.equals(body == null ? null : body.get("thenPending"))) {
            return markPending(code, user);
        }
        recomputeCase(caseId);
        return subDetail(code);
    }

    @Transactional
    public Map<String, Object> markPending(String code, AppUser user) {
        Map<String, Object> s = lockSub(code);
        if (!"RECEIVED".equals(s.get("status"))) {
            throw ApiException.conflict("SUBMANDATE_NOT_RECEIVED", "只有‘已接收’的子委托可转为待处置，当前 " + s.get("status"));
        }
        long caseId = ((Number) s.get("case_id")).longValue();
        List<String> boxes = packageCodesOf(s);
        for (String bc : boxes) {
            db.update("UPDATE delegation_packages SET fulfillment_status='PENDING_DISPOSAL', updated_at=now() "
                    + "WHERE case_id=? AND box_code=?", caseId, bc);
        }
        db.update("UPDATE sub_mandates SET status='PENDING_DISPOSAL', pending_at=now(), updated_at=now() WHERE id=?",
                s.get("id"));
        custody.event("SUB_MANDATE", code, "PENDING_DISPOSAL", "PLANT", "PLANT",
                user == null ? null : user.orgId(), actor(user), "子委托 " + code + " 已接收并进入待处置队列");
        recomputeCase(caseId);
        return subDetail(code);
    }

    @Transactional
    public Map<String, Object> complete(String code, Map<String, Object> body, AppUser user) {
        Map<String, Object> s = lockSub(code);
        String st = (String) s.get("status");
        // 允许从 RECEIVED 直接完成（自动经过待处置），但最终状态/包件状态完整
        if ("RECEIVED".equals(st)) {
            markPending(code, user);
            s = lockSub(code);
            st = (String) s.get("status");
        }
        if (!"PENDING_DISPOSAL".equals(st)) {
            throw ApiException.conflict("SUBMANDATE_NOT_PENDING",
                    "子委托状态 " + st + "，须先‘已接收’并进入‘待处置’后才能完成并签发有效完成回执");
        }
        long caseId = ((Number) s.get("case_id")).longValue();
        String mandateCode = (String) s.get("parent_mandate_code");
        List<String> boxes = packageCodesOf(s);

        String receiptCode = Codes.next("HZ");
        db.insert("""
                INSERT INTO sub_mandate_receipts(code,sub_mandate_code,parent_mandate_code,plant_code,
                  package_codes,status,issued_by_name)
                VALUES (?,?,?,?,?::jsonb,'VALID',?)
                """, receiptCode, code, mandateCode, s.get("plant_code"), Jsonx.write(boxes), actor(user));

        for (String bc : boxes) {
            db.update("""
                    UPDATE delegation_packages SET fulfillment_status='COMPLETED', final_plant_code=?,
                      completion_receipt_code=?, updated_at=now() WHERE case_id=? AND box_code=?
                    """, s.get("plant_code"), receiptCode, caseId, bc);
        }
        db.update("""
                UPDATE sub_mandates SET status='COMPLETED', completed_at=now(), completion_receipt_code=?,
                  updated_at=now() WHERE id=?
                """, receiptCode, s.get("id"));
        if (s.get("commitment_code") != null) {
            db.update("UPDATE plant_commitments SET status='FULFILLED' WHERE code=?", s.get("commitment_code"));
        }
        custody.event("RECEIPT", receiptCode, "SUB_MANDATE_RECEIPT_ISSUED", "PLANT", "PLANT",
                user == null ? null : user.orgId(), actor(user),
                "子委托 " + code + "（厂 " + s.get("plant_code") + "）处置完成，签发有效完成回执 " + receiptCode
                        + "，覆盖包件 " + boxes);
        recomputeParentMandate(mandateCode);
        recomputeCase(caseId);
        Map<String, Object> out = subDetail(code);
        out.put("mandate", mandateDetail(mandateCode));
        return out;
    }

    @Transactional
    public Map<String, Object> invalidateSubReceipt(String receiptCode, boolean lost, Map<String, Object> body, AppUser user) {
        Map<String, Object> r = db.one("SELECT * FROM sub_mandate_receipts WHERE code=? FOR UPDATE", receiptCode);
        if (!"VALID".equals(r.get("status"))) {
            throw ApiException.conflict("RECEIPT_NOT_VALID", "完成回执状态 " + r.get("status") + "，不能再次失效");
        }
        String reason = str(body == null ? Map.of() : body, "reason", "note");
        String newStatus = lost ? "LOST" : "WITHDRAWN";
        db.update("UPDATE sub_mandate_receipts SET status=?, state_changed_at=now(), reason=? WHERE id=?",
                newStatus, reason, r.get("id"));
        // 相关包件不再持有“有效”回执：回退为待处置（保留曾完成的事实事件），原委托重算为未结
        @SuppressWarnings("unchecked")
        List<String> boxes = (List<String>) Views.of(r).getOrDefault("packageCodes", List.of());
        String mandateCode = (String) r.get("parent_mandate_code");
        for (String bc : boxes) {
            db.update("UPDATE delegation_packages SET completion_receipt_code=NULL, fulfillment_status='PENDING_DISPOSAL' "
                    + "WHERE mandate_code=? AND box_code=?", mandateCode, bc);
        }
        db.update("UPDATE sub_mandates SET status='PENDING_DISPOSAL', completion_receipt_code=NULL, updated_at=now() WHERE code=?",
                r.get("sub_mandate_code"));
        custody.event("RECEIPT", receiptCode, lost ? "RECEIPT_LOST" : "RECEIPT_WITHDRAWN", "PLANT", "PLANT",
                user == null ? null : user.orgId(), actor(user),
                "子委托完成回执 " + receiptCode + " " + newStatus + "（历史保留）；对应包件需重新取得有效回执，原委托不能结束");
        recomputeParentMandate(mandateCode);
        return Views.of(db.one("SELECT * FROM sub_mandate_receipts WHERE id=?", r.get("id")));
    }

    private boolean hasValidReceipt(String receiptCode) {
        if (receiptCode == null) return false;
        return db.maybeOne("SELECT id FROM sub_mandate_receipts WHERE code=? AND status='VALID'", receiptCode).isPresent();
    }

    /** 原委托结束条件：全部包件 COMPLETED 且持有 VALID 完成回执；曾有失效回执 → REVIEW_REQUIRED。 */
    @Transactional
    public void recomputeParentMandate(String mandateCode) {
        List<Map<String, Object>> pkgs = db.list(
                "SELECT fulfillment_status, completion_receipt_code FROM delegation_packages WHERE mandate_code=?",
                mandateCode);
        boolean allValid = !pkgs.isEmpty() && pkgs.stream().allMatch(p ->
                "COMPLETED".equals(p.get("fulfillment_status")) && hasValidReceipt((String) p.get("completion_receipt_code")));
        boolean anyInvalidReceipt = db.maybeOne(
                "SELECT id FROM sub_mandate_receipts WHERE parent_mandate_code=? AND status<>'VALID' LIMIT 1",
                mandateCode).isPresent();
        if (allValid) {
            // 取最后一张有效回执作为代表
            Map<String, Object> last = db.one("""
                    SELECT code FROM sub_mandate_receipts WHERE parent_mandate_code=? AND status='VALID'
                    ORDER BY id DESC LIMIT 1
                    """, mandateCode);
            db.update("UPDATE mandates SET status='COMPLETED', valid_receipt_id=NULL, updated_at=now() WHERE code=?",
                    mandateCode);
            custody.event("MANDATE", mandateCode, "MANDATE_COMPLETED", "PLANT", "HOSPITAL", null, "系统",
                    "全部 " + pkgs.size() + " 个包件均已取得有效完成回执，原委托结束 COMPLETED（代表回执 "
                            + last.get("code") + "）");
        } else if (anyInvalidReceipt) {
            db.update("UPDATE mandates SET status='REVIEW_REQUIRED', updated_at=now() WHERE code=?", mandateCode);
        } else {
            db.update("UPDATE mandates SET status='ACTIVE', updated_at=now() WHERE code=?", mandateCode);
        }
    }

    private void recomputeCase(long caseId) {
        Map<String, Object> c = db.one("SELECT * FROM delegation_cases WHERE id=?", caseId);
        String mandateCode = (String) c.get("mandate_code");
        List<Map<String, Object>> pkgs = db.list(
                "SELECT fulfillment_status, completion_receipt_code FROM delegation_packages WHERE case_id=?", caseId);
        boolean allValid = !pkgs.isEmpty() && pkgs.stream().allMatch(p ->
                "COMPLETED".equals(p.get("fulfillment_status")) && hasValidReceipt((String) p.get("completion_receipt_code")));
        String status;
        if (allValid) status = "DONE";
        else {
            long progressed = pkgs.stream().filter(p -> List.of("SHIPPED", "RECEIVED", "PENDING_DISPOSAL", "COMPLETED")
                    .contains(p.get("fulfillment_status"))).count();
            boolean inFlight = db.maybeOne(
                    "SELECT id FROM sub_mandates WHERE case_id=? AND status IN ('ISSUED','CONFIRMED','APPROVED','IN_TRANSIT','RECEIVED') LIMIT 1",
                    caseId).isPresent();
            if (progressed > 0) status = "PARTIAL";
            else if (inFlight) status = "REBOOKING";
            else status = "OPEN";
        }
        db.update("UPDATE delegation_cases SET status=?, updated_at=now() WHERE id=?", status, caseId);
        recomputeParentMandate(mandateCode);
    }

    // ------------------------------------------------------------------
    // 核心交接单并发护栏（供 ManifestService.handover 调用；基线箱无 delegation 行 → 直接放行）
    // ------------------------------------------------------------------

    @Transactional
    public void assertCoreManifestHandoverAllowed(String coreManifestCode, Collection<String> boxCodes) {
        if (coreManifestCode == null || boxCodes == null || boxCodes.isEmpty()) return;
        Optional<Map<String, Object>> linkedClaim = findClaim(coreManifestCode);
        for (String bc0 : boxCodes) {
            String bc = normalizeBox(bc0);
            Optional<Map<String, Object>> pkg = db.list(
                    "SELECT * FROM delegation_packages WHERE box_code=? ORDER BY id DESC LIMIT 1", bc)
                    .stream().findFirst();
            if (pkg.isEmpty()) continue; // 非 feature-3 包件，基线逻辑不受影响

            // 该核心单本身就是某张领取清单的原单：逐箱看明细是否已撤
            if (linkedClaim.isPresent()) {
                String claimCode = (String) linkedClaim.get().get("code");
                Map<String, Object> item = db.maybeOne(
                        "SELECT * FROM pickup_claim_items WHERE claim_code=? AND box_code=?", claimCode, bc).orElse(null);
                if (item != null && "REVOKED".equals(item.get("status"))) {
                    throw ApiException.conflict("PICKUP_CLAIM_REVOKED",
                            "原交接单/清单 " + coreManifestCode + " 中箱 " + bc
                                    + " 的领取授权已在改委托批准时撤销；旧司机持原清单到场也不能取走该箱。"
                                    + "请核对当前有效领取清单与医院下一步责任。")
                            .with("aliases", List.of("OLD_CLAIM_REVOKED", "CLAIM_REVOKED", "OLD_LIST_REVOKED",
                                    "DRIVER_AUTHORIZATION_REVOKED"))
                            .with("boxCode", bc).with("originalManifestCode", coreManifestCode);
                }
                if (item != null && "ACTIVE".equals(item.get("status"))) continue; // 合法原清单
            }

            // 若该箱已装车，核心远程交车也不允许绕过现场交接
            if ("LOADED".equals(pkg.get().get("fulfillment_status"))) {
                throw ApiException.conflict("ONSITE_HANDOVER_REQUIRED",
                        "箱 " + bc + " 已装车，必须先做明确现场交接，不能远程按未装运箱交车")
                        .with("aliases", List.of("PACKAGE_LOADED_ON_VEHICLE", "PACKAGE_ALREADY_LOADED"))
                        .with("boxCode", bc);
            }

            // 是否存在另一张 ACTIVE 领取清单
            Map<String, Object> active = db.maybeOne("""
                    SELECT i.claim_code, c.core_manifest_code, c.sub_mandate_code, c.plant_code
                    FROM pickup_claim_items i JOIN pickup_claims c ON c.code=i.claim_code
                    WHERE i.box_code=? AND i.status='ACTIVE'
                    """, bc).orElse(null);
            if (active != null && !coreManifestCode.equals(active.get("core_manifest_code"))) {
                throw ApiException.conflict("DOUBLE_PICKUP_CLAIM",
                        "箱 " + bc + " 已在有效领取清单 " + active.get("claim_code")
                                + "（" + active.get("plant_code") + "）上，不能同时凭交接单 "
                                + coreManifestCode + " 再交一车，避免新旧两车同取一箱")
                        .with("aliases", List.of("BOX_ALREADY_CLAIMED", "DOUBLE_CLAIM_CONFLICT",
                                "PACKAGE_ON_ANOTHER_CLAIM_LIST"))
                        .with("boxCode", bc).with("validClaimCode", active.get("claim_code"));
            }
        }
    }

    // ------------------------------------------------------------------
    // 下一步责任（医院视角）与追踪适配
    // ------------------------------------------------------------------

    private String actor(AppUser user) {
        return user == null ? "演示操作人" : user.displayName();
    }

    private List<String> transitionsFor(String status) {
        return switch (status) {
            case "DRAFT" -> List.of("issue", "revoke", "delete");
            case "ISSUED", "PENDING_CONFIRM" -> List.of("confirm", "withdraw");
            case "CONFIRMED" -> List.of("approve", "withdraw");
            case "APPROVED" -> List.of("load", "handover", "receive", "withdraw");
            case "IN_TRANSIT" -> List.of("receive");
            case "RECEIVED" -> List.of("mark-pending", "complete");
            case "PENDING_DISPOSAL" -> List.of("complete");
            case "COMPLETED" -> List.of("withdraw-receipt", "lose-receipt");
            default -> List.of();
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> hospitalNextStep(Map<String, Object> c) {
        String code = (String) c.get("code");
        // 列表行可能没有 subMandates，需要时给概览
        List<Map<String, Object>> subs;
        if (c.containsKey("subMandates") && c.get("subMandates") instanceof List<?> l) {
            subs = (List<Map<String, Object>>) l;
        } else {
            subs = Views.list(db.list("SELECT * FROM sub_mandates WHERE case_id=? ORDER BY seq,id", c.get("id")));
        }
        Map<String, Object> step = new LinkedHashMap<>();
        String caseStatus = (String) c.get("status");
        if ("DONE".equals(caseStatus)) {
            step.put("code", "MANDATE_CLOSED");
            step.put("owner", "HOSPITAL");
            step.put("label", "全部包件已取得有效完成回执，原委托已结束；可归档核对各子委托回执");
            step.put("delegationCode", code);
            return step;
        }
        boolean hasDraft = subs.stream().anyMatch(s -> "DRAFT".equals(s.get("status")));
        boolean hasIssued = subs.stream().anyMatch(s -> List.of("ISSUED", "PENDING_CONFIRM").contains(s.get("status")));
        boolean hasConfirmed = subs.stream().anyMatch(s -> "CONFIRMED".equals(s.get("status")));
        boolean hasWithdrawn = subs.stream().anyMatch(s -> "WITHDRAWN".equals(s.get("status")));
        boolean hasApproved = subs.stream().anyMatch(s -> "APPROVED".equals(s.get("status")));
        boolean hasActiveOps = subs.stream().anyMatch(s ->
                List.of("APPROVED", "IN_TRANSIT", "RECEIVED", "PENDING_DISPOSAL").contains(s.get("status")));

        if (hasConfirmed) {
            step.put("code", "APPROVE_REDELEGATION");
            step.put("owner", "HOSPITAL");
            step.put("label", "新接收方已确认：医院批准改委托（系统原子核对包件未装运并撤销旧领取权、换发新清单）");
        } else if (hasDraft) {
            step.put("code", "ISSUE_OR_REVOKE_DRAFT_SUB");
            step.put("owner", "HOSPITAL");
            step.put("label", "有已拟定但尚未发出的子委托：可发出送确认，或由医院撤销");
        } else if (hasIssued) {
            step.put("code", "AWAIT_RECEIVER_CONFIRM");
            step.put("owner", "PLANT");
            step.put("label", "子委托已发出，等待新接收方确认接收承诺；确认前原厂旧承诺/旧领取权继续有效");
        } else if (hasWithdrawn) {
            step.put("code", "REDELEGATE_AFTER_WITHDRAW");
            step.put("owner", "HOSPITAL");
            step.put("label", "接收方已撤回确认且未接替领取权：请就未结包件重新选择原厂分批或改委托另一合格厂");
        } else if (hasApproved) {
            step.put("code", "AWAIT_AUTHORIZED_PICKUP");
            step.put("owner", "TRANSPORTER");
            step.put("label", "改委托已批准、新领取清单生效：安排对应合格车与司机按新清单取件；旧清单已失效");
        } else if (hasActiveOps) {
            step.put("code", "TRACK_RECEIVE_DISPOSAL");
            step.put("owner", "PLANT");
            step.put("label", "包件已在子委托办理中（接收/待处置/完成回执）；医院可跟踪保管与回执，全部有效后原委托结束");
        } else {
            step.put("code", "CHOOSE_PLAN_AND_SPLIT");
            step.put("owner", "HOSPITAL");
            step.put("label", "按完整包件集合选择：X 原厂一车两趟（15:00）或 X80+Y40 两车并发（13:00），"
                    + "生成子委托并重新确认；不能只改总吨数");
        }
        step.put("delegationCode", code);
        return step;
    }

    private List<Map<String, Object>> nextSteps(Map<String, Object> c,
                                                List<Map<String, Object>> packages,
                                                List<Map<String, Object>> subs) {
        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> h = hospitalNextStep(c);
        steps.add(step("HOSPITAL", "医院交接员", (String) h.get("code"), (String) h.get("label"), true, null));

        long loaded = packages.stream().filter(p -> "LOADED".equals(p.get("fulfillmentStatus"))).count();
        if (loaded > 0) {
            steps.add(step("HOSPITAL/收运", "现场双方", "ONSITE_HANDOVER_REQUIRED",
                    loaded + " 个包件已装车：须办理明确现场交接（卸回医院或现场转车），不能远程改回在医院", true, null));
        }
        boolean approved = subs.stream().anyMatch(s -> "APPROVED".equals(s.get("status")));
        if (approved) {
            steps.add(step("TRANSPORTER", "新清单司机", "PRESENT_VALID_CLAIM",
                    "持当前 ACTIVE 子委托领取清单核验、装车/交车；旧司机持原清单将被 PICKUP_CLAIM_REVOKED 拒绝", true, null));
        }
        boolean pending = subs.stream().anyMatch(s -> "PENDING_DISPOSAL".equals(s.get("status"))
                || "RECEIVED".equals(s.get("status")));
        if (pending) {
            steps.add(step("PLANT", "处置厂", "RECEIVE_QUEUE_COMPLETE",
                    "子委托分别办理 已接收 → 待处置 → 完成并签发有效回执；原委托在全部包件取得有效回执后才结束", true, null));
        }
        return steps;
    }

    private Map<String, Object> step(String role, String roleLabel, String code, String label,
                                     boolean enabled, String reason) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("role", role);
        s.put("roleLabel", roleLabel);
        s.put("code", code);
        s.put("label", label);
        s.put("enabled", enabled);
        if (reason != null) s.put("disabledReason", reason);
        return s;
    }

    // ------------------------------------------------------------------
    // 公开追踪适配：/api/track/{WT|FL|ZW|LQ|HZ}
    // ------------------------------------------------------------------

    public Optional<Map<String, Object>> trackIfFeature(String code) {
        if (code == null) return Optional.empty();
        String c = code.trim().toUpperCase();
        if (db.maybeOne("SELECT id FROM delegation_cases WHERE code=? OR mandate_code=?", c, c).isPresent()) {
            Map<String, Object> d = delegationDetail(c);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("found", true);
            r.put("query", c);
            r.put("type", "DELEGATION");
            r.put("typeLabel", "收运委托分流/重新确认案");
            r.put("status", d.get("status"));
            r.put("delegation", d);
            r.put("mandate", d.get("mandate"));
            r.put("custodian", Map.of("party", "HOSPITAL", "text", "医院（未装运包件仍由医院保管，以各包件保管字段为准）"));
            r.put("nextSteps", d.get("nextSteps"));
            r.put("timeline", Views.list(db.list(
                    "SELECT * FROM custody_events WHERE target_code=? OR target_code=? ORDER BY id",
                    d.get("mandateCode"), d.get("code"))));
            return Optional.of(r);
        }
        if (db.maybeOne("SELECT id FROM sub_mandates WHERE code=?", c).isPresent()) {
            Map<String, Object> s = subDetail(c);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("found", true);
            r.put("query", c);
            r.put("type", "SUB_MANDATE");
            r.put("typeLabel", "分流子委托（独立授权/运输/签收）");
            r.put("status", s.get("status"));
            r.put("subMandate", s);
            r.put("nextSteps", List.of(step("PLANT", "处置厂", "FOLLOW_SUBMANDATE",
                    "子委托状态 " + s.get("status") + "，按 接收→待处置→完成 办理", true, null)));
            r.put("timeline", Views.list(db.list("SELECT * FROM custody_events WHERE target_code=? ORDER BY id", c)));
            return Optional.of(r);
        }
        if (db.maybeOne("SELECT id FROM pickup_claims WHERE code=? OR core_manifest_code=?", c, c).isPresent()) {
            Map<String, Object> cl = claimDetail(c);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("found", true);
            r.put("query", c);
            r.put("type", "PICKUP_CLAIM");
            r.put("typeLabel", "领取授权/可领取清单");
            r.put("status", cl.get("status"));
            r.put("claim", cl);
            r.put("pickupAllowed", cl.get("pickupAllowed"));
            r.put("nextSteps", List.of(step("TRANSPORTER", "司机",
                    Boolean.TRUE.equals(cl.get("pickupAllowed")) ? "PRESENT_CLAIM" : "CLAIM_INVALID",
                    Boolean.TRUE.equals(cl.get("pickupAllowed"))
                            ? "清单有效，可扫码/装车/交车"
                            : "清单已失效或部分撤销：核对每个包件状态与当前有效清单", true, null)));
            return Optional.of(r);
        }
        if (db.maybeOne("SELECT id FROM sub_mandate_receipts WHERE code=?", c).isPresent()) {
            Map<String, Object> rc = Views.of(db.one("SELECT * FROM sub_mandate_receipts WHERE code=?", c));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("found", true);
            r.put("query", c);
            r.put("type", "SUB_MANDATE_RECEIPT");
            r.put("typeLabel", "子委托完成回执");
            r.put("status", rc.get("status"));
            r.put("receipt", rc);
            return Optional.of(r);
        }
        return Optional.empty();
    }
}
