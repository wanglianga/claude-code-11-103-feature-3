<template>
  <div class="page split-page">
    <div class="page-title">收运委托分流与重新确认</div>
    <div class="page-sub">
      处置厂临时下调接收能力后，按<b>完整包件（箱）集合</b>重新安排未装运部分并确认最终处理方；
      不修改预约总吨数、不开箱分装。原委托保留完整包件集合、接收承诺、处理窗口与 16:00 完成期限。
    </div>

    <!-- 工具栏 -->
    <el-card shadow="never" class="mb14">
      <div class="toolbar">
        <el-select v-model="currentCode" placeholder="选择分流办理案" style="width: 320px" @change="loadDetail">
          <el-option v-for="d in delegations" :key="d.code"
            :label="`${d.code}（${statusLabel(d.status)} / ${d.completedCount ?? 0}/${d.packageCount ?? ''}）`"
            :value="d.code" />
        </el-select>
        <el-button @click="loadList"><el-icon><Refresh /></el-icon>&nbsp;刷新列表</el-button>
        <el-button type="primary" :loading="busy" @click="newSample">构造全新题例样例（3×40kg）</el-button>
        <el-button :loading="busy" @click="resetBaseline">重置基线并载入规范样例</el-button>
        <el-button text type="primary" @click="$router.push('/acceptance')">前往验收自检查看自动断言 →</el-button>
      </div>
    </el-card>

    <template v-if="data">
      <!-- 总览 + 医院下一步 -->
      <el-card shadow="never" class="mb14">
        <div class="head-row">
          <div class="head-codes">
            <el-tag size="large" type="primary">{{ data.code }}</el-tag>
            <span class="mono muted">分流办理案</span>
            <el-divider direction="vertical" />
            <el-tag size="large" :type="mandateTag(data.mandate?.status)">{{ mandateLabel(data.mandate?.status) }}</el-tag>
            <span class="mono">{{ data.mandateCode }}</span>
            <el-tag size="small" :type="caseTag(data.status)" style="margin-left:8px">{{ statusLabel(data.status) }}</el-tag>
          </div>
          <div class="head-deadline">
            <el-icon><AlarmClock /></el-icon>
            完成期限 <b>{{ data.deadlineLabel }}</b> · 已完成 {{ data.completedPackageCount }}/{{ data.totalPackageCount }} 包件
          </div>
        </div>
        <el-alert class="mt10" type="success" :closable="false" show-icon>
          <template #title>
            <b>医院看到的下一步责任：</b>{{ data.hospitalNextStep?.label }}
            <el-tag size="small" effect="plain" style="margin-left:8px">{{ data.hospitalNextStep?.code }}</el-tag>
          </template>
        </el-alert>
        <el-alert v-if="data.unresolvedBoxCodes?.length" class="mt10" type="warning" :closable="false" show-icon
          :title="`原委托未结范围：${data.unresolvedBoxCodes.join('、')}（只有全部包件取得有效完成回执，原委托才结束）`" />
        <el-alert v-if="lastError" class="mt10" type="error" show-icon :closable="true" @close="lastError=null"
          :title="`操作被拒绝 [${lastError.code || 'ERROR'}] ${lastError.message}`" />
      </el-card>

      <el-row :gutter="14">
        <!-- 包件集合 -->
        <el-col :xs="24" :lg="14">
          <el-card shadow="never" class="mb14">
            <template #header><b>① 原委托完整包件集合（整箱，禁止分装）</b></template>
            <el-table :data="data.packages" size="small" border>
              <el-table-column prop="seq" label="#" width="42" />
              <el-table-column label="包件/箱" min-width="150">
                <template #default="{row}">
                  <b>{{ row.boxCode }}</b>
                  <div class="mono muted" style="font-size:11px">{{ row.qrCode }}</div>
                </template>
              </el-table-column>
              <el-table-column label="重量" width="70">
                <template #default="{row}">{{ Number(row.weightKg) }}kg</template>
              </el-table-column>
              <el-table-column label="办理状态" width="120">
                <template #default="{row}">
                  <el-tag size="small" :type="pkgTag(row.fulfillmentStatus)">{{ pkgLabel(row.fulfillmentStatus) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="当前保管" min-width="150">
                <template #default="{row}">
                  {{ partyLabel(row.custodyParty) }}
                  <span v-if="row.custodyOrgName" class="muted">· {{ row.custodyOrgName }}</span>
                </template>
              </el-table-column>
              <el-table-column label="最终去向/回执" min-width="160">
                <template #default="{row}">
                  <el-tag v-if="row.finalPlantCode" size="small" type="warning">{{ row.finalPlantCode }}</el-tag>
                  <span v-if="row.completionReceiptCode" class="mono" style="margin-left:6px;font-size:11px">
                    {{ row.completionReceiptCode }}
                  </span>
                  <span v-else class="muted">—</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>

          <!-- 方案比较 -->
          <el-card shadow="never" class="mb14">
            <template #header><b>② 两条分流路线比较（同一批资料均满足截止）</b></template>
            <el-row :gutter="12">
              <el-col :xs="24" :md="12" v-for="p in data.plans" :key="p.id">
                <div class="plan-card" :class="p.id==='X_Y_SPLIT'?'plan-fast':'plan-slow'">
                  <div class="plan-title">{{ p.title }}</div>
                  <div class="plan-finish">最终 {{ p.finalFinishLabel }} 完成</div>
                  <el-descriptions :column="1" size="small" border class="mt8">
                    <el-descriptions-item label="车辆占用">{{ p.vehiclesUsed }} 辆 · {{ p.tripCount }} 趟
                      <span v-if="p.maxConcurrentVehicles===2">· 两车并发</span>
                    </el-descriptions-item>
                    <el-descriptions-item label="接收方/子委托">{{ p.receiverCount }} 厂 · {{ p.subMandateCount }} 个子委托</el-descriptions-item>
                    <el-descriptions-item label="独立授权/运输/签收">{{ p.independentAuthorizations ? '需要（Y 独立办理）' : '否（仍对 X 一个接收方）' }}</el-descriptions-item>
                    <el-descriptions-item label="等炉">{{ p.extraFurnaceWaits ? `多等 ${p.extraFurnaceWaits} 炉` : '无额外等炉' }}</el-descriptions-item>
                    <el-descriptions-item label="截止余量">{{ p.slackMinutes }} 分钟</el-descriptions-item>
                  </el-descriptions>
                  <div class="muted mt8">{{ p.waitingSummary }}</div>
                  <el-button class="mt10" size="small" type="primary" plain :loading="busy"
                    @click="instantiate(p.id)">按此方案生成子委托</el-button>
                </div>
              </el-col>
            </el-row>
            <el-alert class="mt10" type="info" :closable="false" :title="data.planComparison?.tradeoff" />
          </el-card>
        </el-col>

        <!-- 右侧：承诺/车辆 + 旧清单核验 -->
        <el-col :xs="24" :lg="10">
          <el-card shadow="never" class="mb14">
            <template #header><b>接收承诺与处理窗口（承诺占用）</b></template>
            <el-table :data="data.commitments" size="small" border>
              <el-table-column prop="plantCode" label="厂" width="56" />
              <el-table-column label="窗口" width="110">
                <template #default="{row}">{{ row.slotLabel }}–{{ row.finishLabel }}</template>
              </el-table-column>
              <el-table-column label="能力/预留" width="92">
                <template #default="{row}">{{ Number(row.receiveCapacityKg) }}/{{ Number(row.reservedForMandateKg) }}</template>
              </el-table-column>
              <el-table-column label="已占用" width="70">
                <template #default="{row}"><b :class="Number(row.allocatedKg)>0?'occ':''">{{ Number(row.allocatedKg) }}</b></template>
              </el-table-column>
              <el-table-column label="状态" min-width="92">
                <template #default="{row}"><el-tag size="small" :type="commitTag(row.status)">{{ commitLabel(row.status) }}</el-tag></template>
              </el-table-column>
            </el-table>
            <div class="muted mt8">能力变化只让受影响的未执行包件进入重约；新接收方确认前，旧承诺占用不释放。</div>
          </el-card>

          <el-card shadow="never" class="mb14">
            <template #header><b>本趟合格车载量预留（各 80kg）</b></template>
            <el-table :data="data.vehicleReservations" size="small" border>
              <el-table-column prop="vehicleCode" label="车牌" width="110" />
              <el-table-column prop="driverName" label="司机" width="80" />
              <el-table-column label="载量" width="80">
                <template #default="{row}">{{ Number(row.capacityKg) }}kg</template>
              </el-table-column>
              <el-table-column label="合格" width="60">
                <template #default="{row}"><el-tag size="small" type="success">合格</el-tag></template>
              </el-table-column>
            </el-table>
          </el-card>

          <!-- 旧司机持原清单 -->
          <el-card shadow="never" class="mb14 claim-card">
            <template #header><b>③ 领取清单 / 旧司机持原清单到场</b></template>
            <div class="row-gap">
              <el-select v-model="claimCode" size="small" style="flex:1;min-width:200px" placeholder="选择/输入清单号 LQ-… 或原交接单号 MD-…" allow-create filterable>
                <el-option v-for="c in data.claims" :key="c.code"
                  :label="`${c.code} · ${c.status} · ${(c.packageCodes||[]).length}箱`" :value="c.code" />
              </el-select>
              <el-button size="small" @click="verifyClaim(true)">权威核验</el-button>
              <el-button size="small" plain @click="verifyClaim(false)">只看状态</el-button>
            </div>
            <div class="row-gap mt8">
              <el-button size="small" type="warning" plain @click="coreHandover">用原交接单走医院确认交车</el-button>
              <el-button size="small" @click="loadClaimAll">清单装车</el-button>
              <el-button size="small" type="primary" @click="handoverClaimAll">凭清单确认交车</el-button>
            </div>
            <el-alert v-if="claimError" class="mt10" type="error" :closable="false" show-icon
              :title="`${claimError.code}：${claimError.message}`" />
            <div v-if="claimView" class="mt10">
              <el-tag size="small" :type="claimView.pickupAllowed ? 'success' : 'info'">
                清单 {{ claimView.status }} · 可领={{ claimView.activeItemCount }} 已用={{ claimView.usedItemCount }} 已撤={{ claimView.revokedItemCount }}
              </el-tag>
              <el-table :data="claimView.boxResults || claimView.items" size="small" border class="mt8">
                <el-table-column prop="boxCode" label="箱" min-width="130" />
                <el-table-column label="明细状态" width="110">
                  <template #default="{row}">
                    <el-tag size="small" :type="itemTag(row.itemStatus)">{{ itemLabel(row.itemStatus) }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="可领" width="60">
                  <template #default="{row}">{{ row.pickupAllowed === false ? '否' : (row.itemStatus==='ACTIVE' ? '是' : '—') }}</template>
                </el-table-column>
              </el-table>
            </div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 子委托办理 -->
      <el-card shadow="never" class="mb14">
        <template #header><b>④ 子委托分别办理：发出 → 接收方确认 → 医院批准(原子撤旧领取权) → 接收 → 待处置 → 完成回执</b></template>
        <el-empty v-if="!data.subMandates?.length" description="尚未生成子委托：可在上方选择方案落地，或在题例基础上直接新建" />
        <el-row :gutter="12">
          <el-col :xs="24" :md="12" :xl="8" v-for="s in data.subMandates" :key="s.code" style="margin-bottom:12px">
            <el-card shadow="hover" class="sub-card">
              <div class="sub-head">
                <b class="mono">{{ s.code }}</b>
                <el-tag size="small" :type="subTag(s.status)">{{ subLabel(s.status) }}</el-tag>
              </div>
              <div class="mt8"><el-tag size="small" type="warning">{{ s.plantCode }} · {{ s.plantName }}</el-tag></div>
              <div class="sub-meta mt8">
                <div>包件：<b>{{ (s.packageCodes||[]).join('、') }}</b></div>
                <div>{{ s.packageCount }} 箱 / {{ Number(s.totalKg) }}kg · {{ s.slotLabel }}–{{ s.finishLabel }} 处理窗口</div>
                <div>车 {{ s.vehicleCode || '—' }} <span v-if="s.tripNo>1">· 第 {{ s.tripNo }} 趟</span></div>
                <div v-if="s.claimCode" class="mono muted">领取清单 {{ s.claimCode }}</div>
                <div v-if="s.completionReceiptCode" class="mono">回执 {{ s.completionReceiptCode }}</div>
                <div v-if="s.withdrawReason" class="muted">撤回原因：{{ s.withdrawReason }}</div>
                <div v-if="s.revokedReason" class="muted">撤销原因：{{ s.revokedReason }}</div>
              </div>
              <div class="actions mt10">
                <el-button v-if="s.status==='DRAFT'" size="small" type="primary" @click="act(`/sub-mandates/${s.code}/issue`, {}, '已发出，等待接收方确认')">发出</el-button>
                <el-button v-if="s.status==='DRAFT'" size="small" type="danger" plain @click="revokeDraft(s)">医院撤销(未发出)</el-button>

                <el-button v-if="s.status==='ISSUED' || s.status==='PENDING_CONFIRM' || s.status==='DRAFT'" size="small" type="warning"
                  @click="act(`/sub-mandates/${s.code}/confirm`, { note: '接收方确认窗口与能力' }, '接收方已确认承诺')">接收方确认</el-button>

                <el-button v-if="s.status==='CONFIRMED'" size="small" type="success"
                  @click="act(`/sub-mandates/${s.code}/approve`, { supersedeClaimCode: originalClaimCode }, '改委托已批准：旧领取权原子撤销、新清单生效')">医院批准改委托</el-button>
                <el-button v-if="s.status==='CONFIRMED' || s.status==='APPROVED'" size="small" plain
                  @click="act(`/sub-mandates/${s.code}/withdraw`, { reason: '接收方确认后撤回' }, '接收方已撤回，承诺占用释放')">接收方撤回</el-button>

                <el-button v-if="s.status==='APPROVED'" size="small"
                  @click="act(`/pickup-claims/${s.claimCode}/load`, {}, '已装车（再远程改约会被要求现场交接）')">清单装车</el-button>
                <el-button v-if="s.status==='APPROVED'" size="small" type="primary"
                  @click="act(`/pickup-claims/${s.claimCode}/handover`, {}, '医院确认交车，保管转收运方')">凭清单交车</el-button>
                <el-button v-if="s.status==='APPROVED' || s.status==='IN_TRANSIT'" size="small" type="warning"
                  @click="act(`/sub-mandates/${s.code}/receive`, { thenPending: true }, '处置厂已接收并转待处置')">厂接收→待处置</el-button>

                <el-button v-if="s.status==='RECEIVED'" size="small"
                  @click="act(`/sub-mandates/${s.code}/mark-pending`, {}, '已转待处置')">转待处置</el-button>
                <el-button v-if="s.status==='RECEIVED' || s.status==='PENDING_DISPOSAL'" size="small" type="success"
                  @click="act(`/sub-mandates/${s.code}/complete`, {}, '子委托完成并签发有效回执')">处置完成/签回执</el-button>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-card>

      <!-- 已装车现场交接 -->
      <el-card v-if="loadedBoxes.length" shadow="never" class="mb14 onsite-card">
        <template #header><b>⑤ 已装车包件的明确现场交接（不能远程改回“仍在医院”）</b></template>
        <el-tag v-for="b in loadedBoxes" :key="b.boxCode" type="danger" style="margin:0 8px 8px 0">{{ b.boxCode }} · 已装车</el-tag>
        <div>
          <el-button type="danger" plain :loading="busy" @click="onsiteReturn">办理现场交接：原车卸回医院（留痕）</el-button>
        </div>
      </el-card>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api.js'

const delegations = ref([])
const currentCode = ref('')
const data = ref(null)
const busy = ref(false)
const lastError = ref(null)
const claimCode = ref('')
const claimView = ref(null)
const claimError = ref(null)

const loadedBoxes = computed(() => (data.value?.packages || []).filter(p => p.fulfillmentStatus === 'LOADED'))
const originalClaimCode = computed(() => {
  const cs = data.value?.claims || []
  return (cs.find(c => c.coreManifestCode) || cs[0] || {}).code
})
const originalManifestCode = computed(() =>
  (data.value?.claims || []).map(c => c.coreManifestCode).find(Boolean))

async function loadList(selectCode) {
  delegations.value = await api.get('/delegations')
  if (selectCode) currentCode.value = selectCode
  if (!currentCode.value && delegations.value.length) currentCode.value = delegations.value[0].code
  if (currentCode.value) await loadDetail()
}
async function loadDetail() {
  if (!currentCode.value) return
  data.value = await api.get(`/delegations/${currentCode.value}`)
  lastError.value = null
  if (!claimCode.value) claimCode.value = originalClaimCode.value
}
async function newSample() {
  busy.value = true
  try {
    const fx = await api.post('/delegations/setup', {})
    ElMessage.success('已构造全新题例：3 个 40kg 完整箱 + X/Y 窗口 + 两车')
    await loadList(fx.code)
  } catch (e) { showErr(e) } finally { busy.value = false }
}
async function resetBaseline() {
  busy.value = true
  try {
    await api.post('/dev/reset', {})
    ElMessage.success('已重置基线并播种规范题例 FL-F3-DEMO')
    await loadList('FL-F3-DEMO')
  } catch (e) { showErr(e) } finally { busy.value = false }
}

function showErr(e) {
  lastError.value = { code: e.code, message: e.message, data: e.data }
  ElMessage.error(e.code ? `[${e.code}] ${e.message}` : e.message)
}

/** 统一动作：刷新详情，并尽量刷新当前清单视图。 */
async function act(path, body, okMsg) {
  busy.value = true; lastError.value = null
  try {
    await api.post(path, body || {})
    ElMessage.success(okMsg || '操作成功')
    claimView.value = null; claimError.value = null
    await loadDetail()
  } catch (e) { showErr(e) } finally { busy.value = false }
}

async function instantiate(planId) {
  try {
    await ElMessageBox.confirm(`将按 ${planId === 'X_ONLY' ? '只用 X·一车两趟（15:00）' : 'X80+Y40·两车并发（13:00）'} 生成子委托，是否继续？`, '落地分流方案', { type: 'info' })
  } catch { return }
  await act(`/delegations/${currentCode.value}/plans/${planId}/instantiate`, {}, '方案已生成子委托（DRAFT），可逐单发出/确认/批准')
}

async function revokeDraft(s) {
  let reason = '医院撤销尚未发出的子委托'
  try {
    const r = await ElMessageBox.prompt('撤销原因（仅 DRAFT 未发出可无责撤销）', '医院撤销子委托', { inputValue: reason })
    reason = r.value || reason
  } catch { return }
  await act(`/sub-mandates/${s.code}/revoke`, { reason }, '子委托已撤销')
}

async function verifyClaim(strict) {
  claimError.value = null; claimView.value = null
  if (!claimCode.value) return ElMessage.warning('请先选择或输入清单号')
  try {
    const view = await api.post(`/pickup-claims/${claimCode.value}/verify`, { strict: strict ? true : false })
    claimView.value = view
    if (view.verified === false) ElMessage.warning('该清单存在已撤销/不可领包件，详见明细')
    else ElMessage.success('清单核验通过：相关包件仍可领取')
  } catch (e) {
    claimError.value = { code: e.code, message: e.message }
    claimView.value = e.data?.claim || null
  }
}
async function coreHandover() {
  const md = originalManifestCode.value
  if (!md) return ElMessage.warning('当前案没有内置原交接单号（规范样例 FL-F3-DEMO 或题例 setup 才有）')
  try {
    await api.post(`/manifests/${md}/handover`, {})
    ElMessage.success('原交接单交车成功')
    await loadDetail()
  } catch (e) {
    claimError.value = { code: e.code, message: e.message }
    ElMessage.error(`被拦截 [${e.code}] ${e.message}`)
  }
}
async function loadClaimAll() {
  if (!claimCode.value) return
  await act(`/pickup-claims/${claimCode.value}/load`, {}, '清单包件已装车')
}
async function handoverClaimAll() {
  if (!claimCode.value) return
  await act(`/pickup-claims/${claimCode.value}/handover`, {}, '已凭清单确认交车')
}
async function onsiteReturn() {
  try {
    await ElMessageBox.confirm('将对所有“已装车”包件办理现场卸回医院交接并永久留痕，确认？', '现场交接', { type: 'warning' })
  } catch { return }
  const codes = loadedBoxes.value.map(b => b.boxCode)
  await act(`/delegations/${currentCode.value}/onsite-handovers`,
    { boxCodes: codes, mode: 'RETURN_TO_HOSPITAL', note: '医院与收运双方现场清点，原车卸回' },
    '现场交接完成，包件重新属于仍在医院未装运')
}

// ---------- 标签/文案 ----------
const STATUS = {
  OPEN: ['开放安排中', 'primary'], PARTIAL: ['部分已接收/完成', 'warning'],
  REBOOKING: ['重新确认中', 'warning'], DONE: ['全部完成', 'success'], CLOSED: ['已结束', 'info']
}
const statusLabel = s => STATUS[s]?.[0] || s
const caseTag = s => STATUS[s]?.[1] || 'info'
const MANDATE = { ACTIVE: ['委托进行中（未全部完成）', 'warning'], COMPLETED: ['委托结束', 'success'], REVIEW_REQUIRED: ['回执复核中', 'danger'] }
const mandateLabel = s => MANDATE[s]?.[0] || s || '—'
const mandateTag = s => MANDATE[s]?.[1] || 'info'
const PKG = {
  PENDING_UNSHIPPED: ['仍在医院·未装运', 'info'], LOADED: ['已装车', 'danger'], SHIPPED: ['已交车在途', 'primary'],
  RECEIVED: ['厂已接收', 'warning'], PENDING_DISPOSAL: ['待处置', 'warning'], COMPLETED: ['已完成（有效回执）', 'success']
}
const pkgLabel = s => PKG[s]?.[0] || s
const pkgTag = s => PKG[s]?.[1] || 'info'
const partyLabel = p => ({ HOSPITAL: '医院', TRANSPORTER: '收运方', PLANT: '处置厂', CLEANING: '待清洁区' }[p] || p || '—')
const COMMIT = { OFFERED: ['可承诺', 'info'], HELD: ['预占', 'warning'], CONFIRMED: ['已确认占用', 'warning'], RELEASED: ['已释放', 'info'], FULFILLED: ['已履行', 'success'] }
const commitLabel = s => COMMIT[s]?.[0] || s
const commitTag = s => COMMIT[s]?.[1] || 'info'
const SUB = {
  DRAFT: ['草稿·未发出', 'info'], ISSUED: ['已发出待确认', 'warning'], PENDING_CONFIRM: ['待确认', 'warning'],
  CONFIRMED: ['新方已确认·待批准', 'warning'], APPROVED: ['已批准·待取件', 'primary'], CLAIM_ACTIVE: ['领取清单生效', 'primary'],
  IN_TRANSIT: ['在途', 'primary'], RECEIVED: ['已接收', 'warning'], PENDING_DISPOSAL: ['待处置', 'warning'],
  COMPLETED: ['已完成', 'success'], WITHDRAWN: ['接收方已撤回', 'danger'], REVOKED: ['医院已撤销', 'info'], CANCELLED: ['已取消', 'info']
}
const subLabel = s => SUB[s]?.[0] || s
const subTag = s => SUB[s]?.[1] || 'info'
const ITEM = { ACTIVE: ['有效可领', 'success'], REVOKED: ['已撤销', 'danger'], USED: ['已交车', 'info'] }
const itemLabel = s => ITEM[s]?.[0] || s
const itemTag = s => ITEM[s]?.[1] || 'info'

onMounted(loadList)
</script>

<style scoped>
.mb14 { margin-bottom: 14px; }
.mt8 { margin-top: 8px; }
.mt10 { margin-top: 10px; }
.toolbar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.head-row { display: flex; justify-content: space-between; gap: 12px; flex-wrap: wrap; align-items: center; }
.head-codes { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.head-deadline { color: #b45309; font-size: 13px; display: flex; align-items: center; gap: 6px; }
.plan-card { border: 1px solid #e5e7eb; border-radius: 10px; padding: 12px; height: calc(100% - 12px); margin-bottom: 12px; background: #fafafa; }
.plan-fast { border-color: #16a34a; background: #f0fdf4; }
.plan-slow { border-color: #d97706; background: #fffbeb; }
.plan-title { font-weight: 700; font-size: 14px; }
.plan-finish { font-size: 22px; font-weight: 800; margin-top: 4px; color: #0f766e; }
.sub-card { height: 100%; }
.sub-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.sub-meta { font-size: 12.5px; color: #374151; line-height: 1.7; }
.actions { display: flex; flex-wrap: wrap; gap: 6px; }
.row-gap { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.occ { color: #d97706; }
.claim-card { border-color: #f59e0b; }
.onsite-card { border-color: #ef4444; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
</style>
