import { getPayChannels, alipayCashier, alipayQuery } from '@/api/order'

/**
 * 支付宝沙箱支付辅助（手机网站支付）。
 * 与 web 端同一套思路：收银台表单整页跳转 + 回跳后主动查询确认到账。
 */
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

/**
 * 当前页面的完整地址，作为付款后的回跳地址。
 * 必需：后端配置的 return-url 是 http://localhost:3001，手机上 localhost 指向手机自己，
 * 付款成功后支付宝一跳就「页面打不开 / 异常退出」。
 * 同时把 payNo 带上：回跳后订单页据此补查一次到账（notify 回不到内网时的唯一自愈时机）。
 */
function currentReturnUrl(payNo) {
  const { origin, pathname } = window.location
  return `${origin}${pathname}?payNo=${encodeURIComponent(payNo)}`
}

export async function isAlipaySandboxReady() {
  try {
    const res = await getPayChannels()
    return Boolean(res?.data?.alipaySandboxReady)
  } catch (e) {
    return false
  }
}

function submitFormHere(form) {
  // 为什么不用 window.open：收银台下单是网络请求，await 回来之后已经脱离了用户点击手势，
  // 手机浏览器（Safari/Chrome/小米浏览器）的弹窗拦截器会在此时把新窗口干掉，
  // 用户看到的就是「点了没反应 / 提示允许弹窗」。改成当前页直接提交表单整页跳转，
  // 付款完成后由支付宝按 returnUrl 跳回来，再走 settleReturnedPayment 补查到账。
  const holder = document.createElement('div')
  holder.style.display = 'none'
  holder.innerHTML = form
  document.body.appendChild(holder)
  const el = holder.querySelector('form')
  if (!el) {
    holder.remove()
    return false
  }
  // 兜底：确保在本窗口提交，不被后端表单里的 target 带到别处
  el.setAttribute('target', '_self')
  el.submit()
  return true
}

export async function payWithAlipaySandbox(payNo) {
  // 场景必须跟着设备走：手机用 h5（alipay.trade.wap.pay），电脑用 pc（alipay.trade.page.pay）。
  // 写死 h5 时在电脑浏览器上会跳到手机版收银台，常出现「请用手机打开」的拦截页，
  // 而答辩演示的业主端窗口往往就是电脑上的 localhost:3001。
  const isMobile = /Android|iPhone|iPad|iPod|Mobile|HarmonyOS/i.test(navigator.userAgent)
  const scene = isMobile ? 'h5' : 'pc'
  let res
  try {
    res = await alipayCashier(payNo, scene, currentReturnUrl(payNo))
  } catch (e) {
    return { ok: false, message: '支付宝收银台下单失败，请确认沙箱配置' }
  }
  const form = res?.data?.form
  if (!form) {
    return { ok: false, message: '支付宝收银台下单失败：未返回支付表单' }
  }
  if (!submitFormHere(form)) {
    return { ok: false, message: '支付宝返回的支付表单无效，请检查沙箱配置' }
  }
  // 页面正在跳往收银台，调用方不要弹「支付成功」—— 是否真的到账由回跳后的补查决定
  return { ok: true, redirecting: true }
}

/**
 * 从收银台跳回后补查一次到账。
 *
 * 解决「付了钱、页面仍显示待支付」：本地 notify_url 是内网地址，支付宝服务器回调不到，
 * 而回跳后的新页面没有支付上下文，不会主动查询。return_url 上带的 payNo 就是这次
 * 补查的入口。查询必须重试 —— 实测沙箱网关会偶发返回空响应。
 *
 * @returns {Promise<boolean>} 是否确认入账（true 时调用方刷新列表）
 */
export async function settleReturnedPayment() {
  const payNo = new URLSearchParams(window.location.search).get('payNo')
  if (!payNo) {
    return false
  }
  // 先抹掉地址栏参数，避免用户手动刷新时重复查询
  window.history.replaceState({}, '', window.location.pathname)
  for (let i = 0; i < 3; i++) {
    await sleep(1000)
    try {
      const q = await alipayQuery(payNo)
      if (q?.data?.settled) {
        return true
      }
    } catch (e) {
      // 网关抖动，继续重试
    }
  }
  return false
}
