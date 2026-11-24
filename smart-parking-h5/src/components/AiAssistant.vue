<template>
  <div v-if="show" class="ai">
    <!-- 悬浮入口：有 TabBar 的页面抬高避开导航，否则贴底部按钮上方 -->
    <div v-show="!visible" class="ai__entry" :class="{ 'is-flat': !hasTab }">
      <transition name="ai-tip">
        <div v-if="tipVisible" class="ai__tip" @click="open">停车问题问我</div>
      </transition>
      <button class="ai__fab" title="AI 智能客服" @click="open">
        <van-icon name="chat-o" size="22" />
        <span class="ai__fab-badge">AI</span>
      </button>
    </div>

    <van-popup
      v-model:show="visible"
      position="bottom"
      round
      :style="{ height: '78vh' }"
      @opened="scrollBottom"
    >
      <div class="ai__sheet">
        <header class="ai__head">
          <div class="ai__avatar">星</div>
          <div class="ai__id">
            <b>星仔 · 智能客服</b>
            <i><span class="ai__live" /> 在线解答停车问题</i>
          </div>
          <van-icon name="cross" class="ai__close" size="18" @click="visible = false" />
        </header>

        <div ref="bodyRef" class="ai__body">
          <div v-for="(m, i) in messages" :key="i" class="ai__msg" :class="m.role">
            <div class="ai__bubble">{{ m.content }}</div>
          </div>
          <div v-if="loading" class="ai__msg bot">
            <div class="ai__bubble ai__typing"><i /><i /><i /></div>
          </div>
        </div>

        <div class="ai__quick">
          <button v-for="q in quicks" :key="q" class="ai__chip" @click="ask(q)">{{ q }}</button>
        </div>

        <footer class="ai__input">
          <input
            v-model="input"
            placeholder="例如：月卡怎么续费"
            maxlength="120"
            enterkeyhint="send"
            @keyup.enter="send"
          />
          <button :disabled="loading || !input.trim()" @click="send">
            <van-icon name="guide-o" size="18" />
          </button>
        </footer>
      </div>
    </van-popup>
  </div>
</template>

<script setup>
/**
 * 业主端 AI 智能客服（星仔）。
 * 与管理端 AiChatWidget 共用同一个后端接口 /api/ai/chat，
 * 但这里用 Vant + 移动端全屏底部弹层，独立实现（管理端组件依赖 element-plus，不能复用）。
 *
 * 显示条件：已登录 且 不在登录/注册页 —— 未登录时接口必然 401，没必要露出入口。
 */
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { askAi } from '@/api/ai'

const router = useRouter()
const visible = ref(false)
const input = ref('')
const loading = ref(false)
const tipVisible = ref(false)
const bodyRef = ref(null)

/**
 * 路由状态自己维护，不用 `useRoute()` + `computed`。
 * 实测坑：vue-router 的 app 级 route 是 shallowReactive 的 getter 代理，
 * 在 computed 里读 `route.path` 时，登录跳转（push 到 /home）后 computed
 * 不会重算 —— 表现是「登录完不刷新页面，右下角看不到 AI 入口」，
 * 手动 F5 才出现。改成 watch currentRoute 同步到 ref，登录后立即生效。
 */
const path = ref(router.currentRoute.value.path)
const hasTab = ref(router.currentRoute.value.meta?.tab === true)
const loggedIn = ref(!!localStorage.getItem('token'))

watch(
  () => router.currentRoute.value.fullPath,
  () => {
    const cur = router.currentRoute.value
    path.value = cur.path
    hasTab.value = cur.meta?.tab === true
    loggedIn.value = !!localStorage.getItem('token')
  },
  { immediate: true }
)

// 业主视角的快捷问句（与管理端不同：管理端关心运营，业主关心缴费/月卡/预约）
const quicks = ['怎么缴费', '月卡续费', '车位预约', '邀请访客']

const WELCOME = '你好，我是星仔。缴费、月卡续费、车位预约、邀请访客都可以问我。'
const messages = ref([{ role: 'bot', content: WELCOME }])

// 未登录必然 401，登录/注册页不露入口
const show = computed(() => loggedIn.value && !['/login', '/register'].includes(path.value))

// 换账号登录时清空上一轮的对话，避免串话
watch(show, (v) => {
  if (!v) {
    visible.value = false
    messages.value = [{ role: 'bot', content: WELCOME }]
    input.value = ''
  }
})

onMounted(() => {
  // 首次进入提示一次，帮业主发现入口；看过即记，不反复打扰
  if (localStorage.getItem('ai_tip_shown')) return
  tipVisible.value = true
  setTimeout(() => {
    tipVisible.value = false
    localStorage.setItem('ai_tip_shown', '1')
  }, 6000)
})

const scrollBottom = () => {
  if (bodyRef.value) bodyRef.value.scrollTop = bodyRef.value.scrollHeight
}

const open = () => {
  tipVisible.value = false
  localStorage.setItem('ai_tip_shown', '1')
  visible.value = true
}

const ask = (q) => {
  if (loading.value) return
  input.value = q
  send()
}

/** 把已有对话整理成后端认的 history（首条欢迎语不算，role: bot → assistant） */
function buildHistory() {
  return messages.value
    .slice(1)
    .filter((m) => m.content)
    .map((m) => ({ role: m.role === 'bot' ? 'assistant' : 'user', content: m.content }))
}

async function send() {
  const q = input.value.trim()
  if (!q || loading.value) return
  const history = buildHistory()
  messages.value.push({ role: 'user', content: q })
  input.value = ''
  loading.value = true
  await nextTick()
  scrollBottom()
  try {
    const res = await askAi(q, history)
    messages.value.push({
      role: 'bot',
      content: res?.data?.answer || '这个我需要帮您转物业前台确认。'
    })
  } catch (e) {
    // 超时/限流/降级失败都落到这里，不让业主看到空白气泡
    messages.value.push({
      role: 'bot',
      content: e?.message || '智能客服暂时不可用，请稍后再试或联系物业前台。'
    })
  } finally {
    loading.value = false
    await nextTick()
    scrollBottom()
  }
}
</script>

<style scoped>
.ai__entry {
  position: fixed;
  right: var(--sp-pad-page);
  bottom: calc(var(--sp-tabbar-h) + env(safe-area-inset-bottom) + 18px);
  z-index: 1990;
  display: flex;
  align-items: center;
  gap: var(--sp-2);
}

/* 没有 TabBar 的页面（订单详情/通知/月卡等）：抬到底部主按钮上方，避免压住「去支付」 */
.ai__entry.is-flat {
  bottom: calc(84px + env(safe-area-inset-bottom));
}

.ai__tip {
  padding: 7px 12px;
  font-size: 12px;
  color: var(--sp-text);
  background: var(--sp-card);
  border: 1px solid var(--sp-card-border);
  border-radius: var(--sp-radius-pill);
  box-shadow: var(--sp-shadow);
  white-space: nowrap;
}

.ai__fab {
  position: relative;
  width: 52px;
  height: 52px;
  padding: 0;
  border: none;
  border-radius: 50%;
  color: #fff;
  display: grid;
  place-items: center;
  background: var(--sp-grad-brand);
  box-shadow: var(--sp-shadow-hover);
  transition: transform var(--sp-dur-micro) var(--sp-ease);
}

.ai__fab:active {
  transform: scale(0.92);
}

.ai__fab-badge {
  position: absolute;
  top: -2px;
  right: -2px;
  padding: 0 5px;
  height: 16px;
  line-height: 16px;
  font-size: 10px;
  font-weight: 700;
  color: var(--sp-gold);
  background: #fff;
  border: 1px solid var(--sp-gold-soft);
  border-radius: var(--sp-radius-pill);
}

/* ---------- 弹层 ---------- */
.ai__sheet {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--sp-bg);
}

.ai__head {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--sp-3);
  padding: var(--sp-4) var(--sp-pad-page) var(--sp-3);
  background: var(--sp-card);
  border-bottom: 1px solid var(--sp-divider);
}

.ai__avatar {
  width: 36px;
  height: 36px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  font-size: 15px;
  font-weight: 700;
  color: #fff;
  background: var(--sp-grad-brand);
}

.ai__id {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.ai__id b {
  font-size: 15px;
  color: var(--sp-text);
  line-height: var(--sp-line-title);
}

.ai__id i {
  display: flex;
  align-items: center;
  gap: 4px;
  font-style: normal;
  font-size: 11px;
  color: var(--sp-text-3);
}

.ai__live {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--sp-teal);
}

.ai__close {
  padding: var(--sp-2);
  color: var(--sp-text-3);
}

/* ---------- 消息区 ---------- */
.ai__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  -webkit-overflow-scrolling: touch;
  padding: var(--sp-4) var(--sp-pad-page);
  display: flex;
  flex-direction: column;
  gap: var(--sp-3);
}

.ai__msg {
  display: flex;
  max-width: 100%;
}

.ai__msg.user {
  justify-content: flex-end;
}

.ai__bubble {
  max-width: 82%;
  padding: 10px 12px;
  font-size: 14px;
  line-height: var(--sp-line-body);
  border-radius: 14px;
  word-break: break-word;
  white-space: pre-wrap;
}

.ai__msg.bot .ai__bubble {
  color: var(--sp-text);
  background: var(--sp-card);
  border: 1px solid var(--sp-card-border);
  border-top-left-radius: 4px;
}

.ai__msg.user .ai__bubble {
  color: #fff;
  background: var(--sp-brand);
  border-top-right-radius: 4px;
}

.ai__typing {
  display: flex;
  align-items: center;
  gap: 4px;
  height: 20px;
}

.ai__typing i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--sp-text-3);
  animation: ai-bounce 1.2s infinite ease-in-out;
}

.ai__typing i:nth-child(2) {
  animation-delay: 0.15s;
}

.ai__typing i:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes ai-bounce {
  0%, 60%, 100% { transform: translateY(0); opacity: 0.45; }
  30% { transform: translateY(-4px); opacity: 1; }
}

/* ---------- 快捷问句 ---------- */
.ai__quick {
  flex: none;
  display: flex;
  gap: var(--sp-2);
  padding: 0 var(--sp-pad-page) var(--sp-2);
  overflow-x: auto;
  scrollbar-width: none;
}

.ai__quick::-webkit-scrollbar {
  display: none;
}

.ai__chip {
  flex: none;
  min-height: var(--sp-tap-min);
  padding: 6px 14px;
  font-size: 13px;
  color: var(--sp-brand);
  background: var(--sp-brand-soft);
  border: none;
  border-radius: var(--sp-radius-pill);
}

.ai__chip:active {
  transform: scale(0.96);
}

/* ---------- 输入区 ---------- */
.ai__input {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  padding: var(--sp-2) var(--sp-pad-page) calc(var(--sp-3) + env(safe-area-inset-bottom));
  background: var(--sp-card);
  border-top: 1px solid var(--sp-divider);
}

.ai__input input {
  flex: 1;
  min-width: 0;
  height: 40px;
  padding: 0 var(--sp-3);
  font-size: 14px;
  color: var(--sp-text);
  background: var(--sp-surface-2);
  border: 1px solid var(--sp-card-border);
  border-radius: var(--sp-radius-pill);
  outline: none;
}

.ai__input input:focus {
  border-color: var(--sp-brand);
}

.ai__input button {
  flex: none;
  width: 40px;
  height: 40px;
  padding: 0;
  border: none;
  border-radius: 50%;
  color: #fff;
  display: grid;
  place-items: center;
  background: var(--sp-brand);
}

.ai__input button:disabled {
  opacity: 0.4;
}

/* ---------- 过渡 ---------- */
.ai-tip-enter-active,
.ai-tip-leave-active {
  transition: opacity var(--sp-dur-comp) var(--sp-ease), transform var(--sp-dur-comp) var(--sp-ease);
}

.ai-tip-enter-from,
.ai-tip-leave-to {
  opacity: 0;
  transform: translateX(8px);
}
</style>
