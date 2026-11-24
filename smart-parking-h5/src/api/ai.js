import request from '@/utils/request'

/**
 * 智能客服问答（业主端）。
 * 后端 POST /api/ai/chat 接收 { question, history }，返回 { answer, provider, model }。
 * history 用于多轮上下文，元素形如 { role: 'user' | 'assistant', content: '...' }。
 */
export function askAi(question, history = []) {
  return request({
    url: '/ai/chat',
    method: 'post',
    data: { question, history },
    // 大模型首次调用比普通接口慢，覆盖全局 15s 默认值（后端读取超时 20s）
    timeout: 25000
  })
}
