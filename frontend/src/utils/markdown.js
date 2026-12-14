import MarkdownIt from 'markdown-it'
import DOMPurify from 'dompurify'
import katex from 'katex'

const md = new MarkdownIt({
  html: false,
  breaks: true,
  linkify: true
})

const defaultLinkOpen = md.renderer.rules.link_open || ((tokens, idx, options, env, self) => self.renderToken(tokens, idx, options))

// 强制为 Markdown 外链补充新标签页与安全隔离属性，防止点击链接跳离 SPA。
md.renderer.rules.link_open = (tokens, idx, options, env, self) => {
  tokens[idx].attrSet('target', '_blank')
  tokens[idx].attrSet('rel', 'noopener noreferrer')
  return defaultLinkOpen(tokens, idx, options, env, self)
}

const defaultHeadingOpen =
  md.renderer.rules.heading_open || ((tokens, idx, options, env, self) => self.renderToken(tokens, idx, options))

// 为标题元素附加可读文本与完整层级路径标识，供引用跳转精确定位并区分同名小节。
md.renderer.rules.heading_open = (tokens, idx, options, env, self) => {
  const inlineToken = tokens[idx + 1]
  if (inlineToken && inlineToken.type === 'inline' && inlineToken.content) {
    const rawHeading = inlineToken.content.trim()
    const level = Number(String(tokens[idx].tag || '').slice(1)) || 1
    tokens[idx].attrSet('data-cm-heading', rawHeading)
    if (Array.isArray(env?.headingStack)) {
      while (env.headingStack.length && env.headingStack[env.headingStack.length - 1].level >= level) {
        env.headingStack.pop()
      }
      env.headingStack.push({ level, text: rawHeading.slice(0, 88) })
      tokens[idx].attrSet(
        'data-cm-heading-path',
        env.headingStack.map(item => item.text).join(' / ')
      )
    }
  }
  return defaultHeadingOpen(tokens, idx, options, env, self)
}

const defaultFence =
  md.renderer.rules.fence || ((tokens, idx, options, env, self) => self.renderToken(tokens, idx, options))

// 为围栏代码块包裹语言标识与复制/展开工具栏，改善窄屏下长代码阅读与核对体验。
md.renderer.rules.fence = (tokens, idx, options, env, self) => {
  const rawFence = defaultFence(tokens, idx, options, env, self)
  const info = (tokens[idx]?.info || '').trim().split(/\s+/)[0] || 'text'
  const langLabel = md.utils.escapeHtml(info.toUpperCase())
  return (
    `<div class="cm-code-block">` +
    `<div class="cm-code-head">` +
    `<span class="cm-code-lang">${langLabel}</span>` +
    `<div class="cm-code-actions">` +
    `<button type="button" class="cm-code-btn" data-cm-action="copy">复制</button>` +
    `<button type="button" class="cm-code-btn" data-cm-action="expand">展开</button>` +
    `</div></div>` +
    rawFence +
    `</div>`
  )
}

/**
 * 规范化标题文本用于小节锚点模糊匹配（折叠空白并转小写）。
 * @param {string} text 原始标题或面包屑文本
 * @returns {string} 规范化后的标题键
 */
export function normalizeHeadingKey(text) {
  return String(text || '')
    .replace(/\s+/g, ' ')
    .trim()
    .toLowerCase()
}

/**
 * 规范化引用原文或段落纯文本用于跨格式句级匹配（清理省略号、空白及标点符号差异）。
 * @param {string} text 待规范化文本
 * @returns {string} 紧凑匹配键
 */
export function normalizeQuoteSearchText(text) {
  return String(text || '')
    .replace(/[…]+$/g, '')
    .toLowerCase()
    .replace(/[\s`'".,!?;:()[\]{}<>/\\|·•—–\-+=_*~，。！？；：（）【】《》、]+/g, '')
}

/**
 * 从候选块文本数组中找出与句级引用摘录最匹配的块下标（优先最短完整包含，其次核心前缀与双字重合度）。
 * @param {string[]} blockTexts 小节或全文候选块纯文本列表
 * @param {string} quoteText 后端返回的句级原文摘录
 * @returns {number} 命中的候选块下标；未达到置信阈值时返回 -1
 */
export function findBestQuoteBlockIndex(blockTexts, quoteText) {
  if (!Array.isArray(blockTexts) || !blockTexts.length) return -1
  const target = normalizeQuoteSearchText(quoteText)
  if (target.length < 4) return -1

  const norms = blockTexts.map(item => normalizeQuoteSearchText(item))

  // 1. 优先精确完整包含，且在同时命中外层容器与内部句块时选中字符更紧凑的精确块
  let bestExactIdx = -1
  let bestExactLen = Infinity
  for (let i = 0; i < norms.length; i++) {
    const norm = norms[i]
    if (!norm) continue
    const contained =
      norm.includes(target) || (target.length >= 16 && norm.length >= 12 && target.includes(norm))
    if (contained && norm.length < bestExactLen) {
      bestExactLen = norm.length
      bestExactIdx = i
    }
  }
  if (bestExactIdx >= 0) return bestExactIdx

  // 2. 前缀锚点包含（兼容表格行拼接、末尾截断或局部行内公式文本差异）
  const anchors = [
    target.slice(0, Math.min(22, target.length)),
    target.slice(0, Math.min(12, target.length))
  ].filter(a => a.length >= 8)
  for (const anchor of anchors) {
    let bestAnchorIdx = -1
    let bestAnchorLen = Infinity
    for (let i = 0; i < norms.length; i++) {
      if (norms[i].includes(anchor) && norms[i].length < bestAnchorLen) {
        bestAnchorLen = norms[i].length
        bestAnchorIdx = i
      }
    }
    if (bestAnchorIdx >= 0) return bestAnchorIdx
  }

  // 3. 双字切片与英文标识重合度打分兜底
  const grams = new Set()
  for (let i = 0; i <= target.length - 2; i++) {
    grams.add(target.slice(i, i + 2))
  }
  if (grams.size < 4) return -1

  let bestScore = 0
  let bestIdx = -1
  for (let i = 0; i < norms.length; i++) {
    const norm = norms[i]
    if (norm.length < 6) continue
    let hits = 0
    for (const g of grams) {
      if (norm.includes(g)) hits++
    }
    const ratio = hits / grams.size
    if (hits >= 4 && ratio >= 0.45 && ratio > bestScore) {
      bestScore = ratio
      bestIdx = i
    }
  }
  return bestIdx
}

/**
 * 按完整标题路径优先、父级约束次之的顺序，从文档标题列表中定位最匹配的索引，避免同名子标题误跳。
 * @param {Array<{ heading?: string, path?: string }>} headings 文档内渲染后的标题元数据列表
 * @param {string} sectionTitle 引用记录中的小节面包屑标题
 * @returns {number} 命中的标题下标，未命中返回 -1
 */
export function findHeadingTargetIndex(headings, sectionTitle) {
  if (!Array.isArray(headings) || !headings.length) return -1
  const targetSegments = String(sectionTitle || '')
    .split(' / ')
    .map(part => normalizeHeadingKey(part))
    .filter(Boolean)
  if (!targetSegments.length) return -1

  const targetPathKey = targetSegments.join(' / ')
  const normalized = headings.map(item => {
    const headingKey = normalizeHeadingKey(item?.heading)
    const pathSegments = String(item?.path || item?.heading || '')
      .split(' / ')
      .map(part => normalizeHeadingKey(part))
      .filter(Boolean)
    return {
      headingKey,
      pathSegments,
      pathKey: pathSegments.join(' / ')
    }
  })

  // 1. 完整路径精确匹配（兼容后端切片标题超过 180 字符时的前缀匹配）
  const exactPathIdx = normalized.findIndex(
    item =>
      item.pathKey === targetPathKey ||
      (targetPathKey.length >= 160 && item.pathKey.startsWith(targetPathKey))
  )
  if (exactPathIdx >= 0) return exactPathIdx

  // 2. 多级路径末尾精确后缀匹配，兼容文档缺少 H1 章节头或仅包含部分父级标题的情况
  if (targetSegments.length >= 2) {
    for (let k = targetSegments.length; k >= 2; k--) {
      const suffix = targetSegments.slice(-k)
      const suffixIdx = normalized.findIndex(item => {
        if (item.pathSegments.length < k) return false
        const offset = item.pathSegments.length - k
        return suffix.every((seg, i) => item.pathSegments[offset + i] === seg)
      })
      if (suffixIdx >= 0) return suffixIdx
    }

    // 3. 父子联合包含匹配：要求末段匹配自身标题且父级路径包含直接上级标题
    const leafSeg = targetSegments[targetSegments.length - 1]
    const parentSeg = targetSegments[targetSegments.length - 2]
    const parentChildIdx = normalized.findIndex(item => {
      const leafOk =
        item.headingKey === leafSeg ||
        (leafSeg.length >= 2 && (item.headingKey.includes(leafSeg) || leafSeg.includes(item.headingKey)))
      if (!leafOk) return false
      const ancestors = item.pathSegments.slice(0, -1)
      return ancestors.some(
        anc =>
          anc === parentSeg ||
          (parentSeg.length >= 2 && (anc.includes(parentSeg) || parentSeg.includes(anc)))
      )
    })
    if (parentChildIdx >= 0) return parentChildIdx

    // 4. 若完整父子组合仍未命中，优先回退到所属父级小节标题，防止错跳到前序章节下的同名子标题
    const parentFallbacks = targetSegments.slice(0, -1).reverse()
    for (const parentCand of parentFallbacks) {
      const exactParentIdx = normalized.findIndex(item => item.headingKey === parentCand)
      if (exactParentIdx >= 0) return exactParentIdx
      if (parentCand.length >= 2) {
        const fuzzyParentIdx = normalized.findIndex(
          item => item.headingKey.includes(parentCand) || parentCand.includes(item.headingKey)
        )
        if (fuzzyParentIdx >= 0) return fuzzyParentIdx
      }
    }
  }

  // 5. 单段标题或所有父段均未命中时，按末级标题精确/包含兜底
  const leaf = targetSegments[targetSegments.length - 1]
  const exactLeafIdx = normalized.findIndex(item => item.headingKey === leaf)
  if (exactLeafIdx >= 0) return exactLeafIdx
  if (leaf.length >= 2) {
    return normalized.findIndex(item => item.headingKey.includes(leaf) || leaf.includes(item.headingKey))
  }
  return -1
}

/**
 * 使用 KaTeX 渲染单个数学表达式片段，异常语法时安全降级为原文本。
 * @param {string} expr LaTeX 数学表达式
 * @param {boolean} displayMode 是否块级居中展示
 * @returns {string} 渲染后的 HTML 字符串
 */
function renderMath(expr, displayMode) {
  try {
    return katex.renderToString(expr.trim(), {
      displayMode,
      throwOnError: false,
      strict: 'ignore',
      output: 'html'
    })
  } catch {
    return expr
  }
}

/**
 * 判断解析后的文档插图地址是否为受信任的站内资料资源路径。
 * @param {string} url 待校验的资源链接
 * @returns {boolean} 仅允许以 /api/v1/ 开头的合法相对路径
 */
function isSafeInternalAssetUrl(url) {
  return typeof url === 'string' && /^\/api\/v1\/[A-Za-z0-9/_\-?=&.%]+$/.test(url)
}

/**
 * 将 AI 回答或文档标准 Markdown 与 LaTeX 数学公式安全渲染为净化后的 HTML，支持表格横向滚动包裹、代码块工具栏、站内插图解析与页码分隔显示。
 * @param {string} content 原始 Markdown 文本
 * @param {{ resolveAssetUrl?: (assetKey: string, alt: string) => string, showPageBadges?: boolean }} [options] 渲染可选配置
 * @returns {string} 经过 DOMPurify 净化的安全 HTML
 */
export function renderSafeMarkdown(content, options = {}) {
  if (!content) return ''
  const { resolveAssetUrl, showPageBadges = false } = options
  let source = String(content)

  // 1. 先保护围栏代码块与行内代码，避免代码中的 $、\[、页码注释或示例图片语法被误解析
  const codeTokens = []
  source = source.replace(/```[\s\S]*?```|`[^`\n]+`/g, match => {
    const key = `@@CMCODE_${codeTokens.length}@@`
    codeTokens.push(match)
    return key
  })

  // 1.1 按需解析页码注释标记 <!-- page: N -->，供管理员对照原件物理页码
  const pageTokens = []
  if (showPageBadges) {
    source = source.replace(/<!--\s*page:\s*(\d+)\s*-->/g, (_, pageNo) => {
      const key = `CMPAGEPH_${pageTokens.length}_ENDPH`
      pageTokens.push(pageNo)
      return `\n\n${key}\n\n`
    })
  }

  // 1.2 解析标准 Markdown 内部的站内资源协议 asset://<assetKey>，仅放行合法 /api/v1/ 路径
  source = source.replace(
    /!\[([^\]]*)\]\(asset:\/\/([A-Za-z0-9._-]+)(?:\s+"[^"]*")?\)/g,
    (_, alt, assetKey) => {
      const resolved = typeof resolveAssetUrl === 'function' ? resolveAssetUrl(assetKey, alt) : ''
      if (isSafeInternalAssetUrl(resolved)) {
        return `![${alt}](${resolved})`
      }
      const label = alt?.trim() || assetKey
      return `[插图待加载：${label}]`
    }
  )

  // 2. 提取并渲染块级公式（$$...$$、\[...\]）与行内公式（\(...\)、$...$）
  const mathHtmlTokens = []
  const stashMath = (expr, displayMode) => {
    const key = `CMMATHPH_${mathHtmlTokens.length}_ENDPH`
    mathHtmlTokens.push(renderMath(expr, displayMode))
    return displayMode ? `\n\n${key}\n\n` : key
  }

  source = source.replace(/\$\$([\s\S]+?)\$\$/g, (_, expr) => stashMath(expr, true))
  source = source.replace(/\\\[([\s\S]+?)\\\]/g, (_, expr) => stashMath(expr, true))
  source = source.replace(/\\\(([\s\S]+?)\\\)/g, (_, expr) => stashMath(expr, false))
  source = source.replace(/(?<!\\)\$(?!\s)([^$\n]*?[^\s$\\])\$(?![0-9])/g, (_, expr) => stashMath(expr, false))

  // 3. 还原代码片段后执行 Markdown 渲染（每次传入独立 headingStack 计算完整小节路径）
  source = source.replace(/@@CMCODE_(\d+)@@/g, (_, index) => codeTokens[Number(index)] || '')
  let rendered = md.render(source, { headingStack: [] })

  // 4. 还原页码分隔提示与 KaTeX 片段，并为表格包裹横向滚动容器，避免窄栏下表头被拆成单字竖排
  if (pageTokens.length) {
    rendered = rendered.replace(/<p>CMPAGEPH_(\d+)_ENDPH<\/p>|CMPAGEPH_(\d+)_ENDPH/g, (_, idxA, idxB) => {
      const pageNo = pageTokens[Number(idxA ?? idxB)]
      return pageNo ? `<div class="md-page-divider"><span>原件第 ${pageNo} 页</span></div>` : ''
    })
  }
  rendered = rendered.replace(/CMMATHPH_(\d+)_ENDPH/g, (_, index) => mathHtmlTokens[Number(index)] || '')
  rendered = rendered.replace(/<table([\s\S]*?)<\/table>/g, '<div class="md-table-wrap"><table$1</table></div>')

  return DOMPurify.sanitize(rendered, {
    USE_PROFILES: { html: true },
    FORBID_TAGS: ['script', 'iframe', 'object', 'embed'],
    ADD_ATTR: ['target', 'rel', 'style', 'aria-hidden', 'loading', 'data-cm-heading', 'data-cm-heading-path', 'data-cm-action', 'type']
  })
}
