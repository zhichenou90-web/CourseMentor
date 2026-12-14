import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 仅代理同源 /api/v1 到 Spring Boot 业务后端，禁止暴露 /internal/v1，并拆分第三方 Vendor 分包
export default defineConfig({
  plugins: [vue()],
  build: {
    rollupOptions: {
      output: {
        manualChunks: {
          'vue-vendor': ['vue', 'vue-router', 'pinia'],
          'element-plus': ['element-plus', '@element-plus/icons-vue'],
          'markdown-vendor': ['markdown-it', 'dompurify'],
          'katex-vendor': ['katex'],
          'pdf-vendor': ['pdfjs-dist'],
          'http-vendor': ['axios']
        }
      }
    }
  },
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: {
      '/api/v1': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: true
      }
    }
  }
})
