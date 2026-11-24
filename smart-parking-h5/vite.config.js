import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import os from 'node:os'
import { fileURLToPath, URL } from 'node:url'

/**
 * 启动时只打印「手机真正能连上的地址」。
 *
 * 背景（实测踩坑，2026-11-24）：host='0.0.0.0' 时 vite 会把本机**所有**网卡的 IPv4
 * 都列成 Network 地址，包括 VMware VMnet1/VMnet8 这类没拿到 DHCP 的虚拟网卡 ——
 * Windows 会给它们自动分配 169.254.x.x（APIPA 链路本地地址）。这种地址只有在链路
 * 上完全没有 DHCP 服务器时才"有意义"，手机连它必然超时、页面根本打不开。
 *
 * 实测就踩了：vite 打印 169.254.21.55 / 169.254.127.78，照着输进去打不开，
 * 真正的地址是 WLAN 的 10.77.208.121（连手机热点时由热点 DHCP 分配）。
 */
function lanAddressPlugin() {
  return {
    name: 'sp-lan-address',
    configureServer(server) {
      server.httpServer?.once('listening', () => {
        try {
          const addr = server.httpServer.address()
          const port = addr && typeof addr === 'object' ? addr.port : server.config.server.port
          const list = []
          for (const [name, nets] of Object.entries(os.networkInterfaces())) {
            for (const net of nets || []) {
              if (net.family !== 'IPv4' || net.internal) continue
              // APIPA 链路本地地址：手机绝对连不上，直接丢掉
              if (net.address.startsWith('169.254.')) continue
              if (net.address.startsWith('127.')) continue
              list.push({ name, address: net.address })
            }
          }
          // 虚拟网卡（VMware / Hyper-V / WSL，如 vEthernet (WSL) 的 172.25.x.x）手机同样连不上，
          // 真实网卡存在时一律不打印，避免又多一个错误答案；只有真实网卡全无时才退回去全列。
          const isVirtual = /vmware|virtualbox|vethernet|hyper-v|wsl|docker|bluetooth|蓝牙/i
          const real = list.filter((item) => !isVirtual.test(item.name))
          const shown = real.length > 0 ? real : list

          const lines = ['', `  本机   ➜  http://localhost:${port}/`, '']
          if (shown.length === 0) {
            lines.push('  手机访问  ➜  未找到局域网地址，请确认电脑已连上 WiFi')
          } else {
            lines.push('  手机访问（手机与电脑连同一个 WiFi，用下面这个地址）:')
            for (const item of shown) {
              lines.push(`  ➜  http://${item.address}:${port}/    [${item.name}]`)
            }
            lines.push('')
            lines.push('  提示：169.254.x.x 是网卡没拿到 IP 时的假地址，不要用。')
          }
          lines.push('')
          server.config.logger.info(lines.join('\n'))
        } catch (e) {
          server.config.logger.warn(`[sp-lan-address] 打印局域网地址失败：${e.message}`)
        }
      })
    }
  }
}

// 业主端 H5：开发端口 3001，/api 代理到网关 8080
export default defineConfig({
  plugins: [vue(), lanAddressPlugin()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url))
    }
  },
  server: {
    host: '0.0.0.0',
    port: 3001,
    // 端口被占用时直接报错，而不是悄悄换到 3002 —— 文档、代理、E2E 全按 3001 写，
    // 实际跑在别的端口时极难发现。见 AGENTS.md「前端端口铁律」。
    strictPort: true,
    // 关掉 vite 自带的地址列表（它会把 169.254 虚拟网卡也列出来误导人），由上面的插件接管
    printUrls: false,
    proxy: {
      '/api': {
        // 用 127.0.0.1 而非 localhost：Node 18+ 会把 localhost 优先解析成 ::1，偶发代理 500/超时。
        target: 'http://127.0.0.1:8080',
        changeOrigin: true,
        // 手机用热点/局域网 IP 访问时，浏览器给 POST 带 Origin: http://192.168.137.1:3001，
        // 而网关 globalcors 白名单（SP_CORS_ORIGINS）只放了 localhost/127.0.0.1，
        // 网关遂返回 403 且响应体为空 —— 前端 safeMessage 无 message 可读，只能弹「请求失败」。
        // 手机↔vite 是同源，vite→网关是服务端转发，这一跳本不该带 Origin，摘掉即可。
        configure: (proxy) => {
          proxy.on('proxyReq', (proxyReq) => proxyReq.removeHeader('origin'))
        }
      }
    }
  }
})
