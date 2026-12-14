/**
 * 将给定纯文本复制到系统剪贴板，支持不支持 navigator.clipboard 时的隐藏文本框降级策略。
 * @param {string} text 待复制的代码内容
 * @returns {Promise<boolean>} 是否复制成功
 */
export async function copyCodeText(text) {
  if (!text) return false
  if (navigator?.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 回退到旧式选区复制
    }
  }
  try {
    const area = document.createElement('textarea')
    area.value = text
    area.setAttribute('readonly', '')
    area.style.position = 'fixed'
    area.style.left = '-9999px'
    document.body.appendChild(area)
    area.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(area)
    return ok
  } catch {
    return false
  }
}

/**
 * 处理渲染后 Markdown 容器内的代码块工具栏点击事件（复制或展开全屏核对弹窗）。
 * @param {MouseEvent} event 容器点击事件
 * @param {(payload: { code: string, lang: string }) => void} onExpand 触发展开弹窗时的回调
 */
export async function handleMarkdownCodeAction(event, onExpand) {
  const btn = event.target?.closest?.('button[data-cm-action]')
  if (!btn) return
  const block = btn.closest('.cm-code-block')
  const codeEl = block?.querySelector('pre code')
  if (!codeEl) return
  const code = codeEl.textContent || ''
  const action = btn.getAttribute('data-cm-action')

  if (action === 'copy') {
    const ok = await copyCodeText(code)
    if (ok) {
      const origin = btn.textContent
      btn.textContent = '已复制'
      setTimeout(() => {
        btn.textContent = origin || '复制'
      }, 1500)
    }
    return
  }

  if (action === 'expand' && typeof onExpand === 'function') {
    const lang = block.querySelector('.cm-code-lang')?.textContent || 'CODE'
    onExpand({ code, lang })
  }
}
