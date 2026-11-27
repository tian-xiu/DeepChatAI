package com.kristian.deepchatai

import android.graphics.BitmapFactory
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

interface ChatActions {
    fun onCopy(msg: ChatMessage)
    fun onRegenerate(msg: ChatMessage)
    fun onEditUser(msg: ChatMessage)
    fun onBranch(msg: ChatMessage)
    fun onImageClick(path: String)
}

/** 聊天消息列表：用户气泡 + AI 消息（思考折叠、Markdown、引用、用量、操作行）。 */
class ChatAdapter(
    private val items: MutableList<ChatMessage>,
    private val actions: ChatActions,
    private val codeBg: Int,
    private val quoteColor: Int,
    private val mutedColor: Int
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** 流式进行中的消息 id（思考默认展开）。 */
    var streamingMessageId: Long = -1

    private val expandedReasoning = mutableSetOf<Long>()

    companion object {
        private const val TYPE_USER = 0
        private const val TYPE_ASSISTANT = 1
    }

    override fun getItemViewType(position: Int): Int =
        if (items[position].role == "user") TYPE_USER else TYPE_ASSISTANT

    override fun getItemCount(): Int = items.size

    class UserHolder(view: View) : RecyclerView.ViewHolder(view) {
        val thumbRow: LinearLayout = view.findViewById(R.id.thumbRow)
        val text: TextView = view.findViewById(R.id.userText)
        val copyBtn: TextView = view.findViewById(R.id.actionCopy)
        val editBtn: TextView = view.findViewById(R.id.actionEdit)
        val branchBtn: TextView = view.findViewById(R.id.actionBranch)
    }

    class AssistantHolder(view: View) : RecyclerView.ViewHolder(view) {
        val toolEvents: TextView = view.findViewById(R.id.toolEvents)
        val reasoningHeader: LinearLayout = view.findViewById(R.id.reasoningHeader)
        val reasoningToggle: TextView = view.findViewById(R.id.reasoningToggle)
        val reasoningBody: TextView = view.findViewById(R.id.reasoningBody)
        val contentContainer: LinearLayout = view.findViewById(R.id.contentContainer)
        val citations: TextView = view.findViewById(R.id.citationsText)
        val usage: TextView = view.findViewById(R.id.usageText)
        val copyBtn: TextView = view.findViewById(R.id.actionCopy)
        val regenBtn: TextView = view.findViewById(R.id.actionRegen)
        val branchBtn: TextView = view.findViewById(R.id.actionBranch)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_USER) {
            UserHolder(inflater.inflate(R.layout.item_message_user, parent, false))
        } else {
            AssistantHolder(inflater.inflate(R.layout.item_message_assistant, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = items[position]
        if (holder is UserHolder) bindUser(holder, msg) else bindAssistant(holder as AssistantHolder, msg)
    }

    private fun bindUser(holder: UserHolder, msg: ChatMessage) {
        holder.text.text = msg.content
        // 图片缩略图
        holder.thumbRow.removeAllViews()
        if (msg.imagePaths.isNotEmpty()) {
            holder.thumbRow.visibility = View.VISIBLE
            for (path in msg.imagePaths) {
                val iv = ImageView(holder.itemView.context)
                val size = dp(holder.itemView.context, 72)
                iv.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = dp(holder.itemView.context, 6)
                }
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.setImageBitmap(loadThumb(path, 144))
                iv.setOnClickListener { actions.onImageClick(path) }
                holder.thumbRow.addView(iv)
            }
        } else {
            holder.thumbRow.visibility = View.GONE
        }
        holder.copyBtn.setOnClickListener { actions.onCopy(msg) }
        holder.editBtn.setOnClickListener { actions.onEditUser(msg) }
        holder.branchBtn.setOnClickListener { actions.onBranch(msg) }
    }

    private fun bindAssistant(holder: AssistantHolder, msg: ChatMessage) {
        // 联网工具状态行
        if (msg.toolEvents.isNotBlank()) {
            holder.toolEvents.visibility = View.VISIBLE
            holder.toolEvents.text = msg.toolEvents
        } else {
            holder.toolEvents.visibility = View.GONE
        }
        // 思考过程（流式时默认展开，完成后默认折叠）
        val isStreaming = msg.id == streamingMessageId
        if (msg.reasoning.isNotBlank()) {
            holder.reasoningHeader.visibility = View.VISIBLE
            val expanded = isStreaming || expandedReasoning.contains(msg.id)
            holder.reasoningToggle.text = if (expanded) "收起 ▲" else "展开 ▼"
            holder.reasoningBody.visibility = if (expanded) View.VISIBLE else View.GONE
            holder.reasoningBody.text = msg.reasoning
            holder.reasoningHeader.setOnClickListener {
                if (expandedReasoning.contains(msg.id)) expandedReasoning.remove(msg.id)
                else expandedReasoning.add(msg.id)
                notifyItemChanged(items.indexOf(msg))
            }
        } else {
            holder.reasoningHeader.visibility = View.GONE
            holder.reasoningBody.visibility = View.GONE
        }
        // 正文（Markdown 分块渲染；流式中整段重渲染）。
        // 普通文本块一个 TextView 正常换行；表格块包进 HorizontalScrollView，
        // 超宽表格可横向滑动（表格内不启用文本选择，保证滑动顺畅；
        // 整条消息仍可用底部“复制”）。
        holder.contentContainer.removeAllViews()
        val ctx = holder.itemView.context
        fun makeTextView(): TextView {
            return TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                textSize = 16f
                setLineSpacing(dp(ctx, 2).toFloat(), 1f)
                setPadding(0, dp(ctx, 4), 0, 0)
                setTextIsSelectable(true)
                movementMethod = LinkMovementMethod.getInstance()
            }
        }
        if (msg.content.isNotBlank()) {
            for (block in Markdown.renderBlocks(msg.content, codeBg, quoteColor, mutedColor)) {
                if (block.isTable) {
                    val hsv = HorizontalScrollView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        isHorizontalScrollBarEnabled = true
                    }
                    val tableView = TextView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        text = block.spanned
                        movementMethod = LinkMovementMethod.getInstance()
                        textSize = 16f
                        setLineSpacing(dp(ctx, 2).toFloat(), 1f)
                        setPadding(0, dp(ctx, 4), 0, 0)
                        setTextIsSelectable(false)
                    }
                    hsv.addView(tableView)
                    holder.contentContainer.addView(hsv)
                } else {
                    val tv = makeTextView()
                    tv.text = block.spanned
                    holder.contentContainer.addView(tv)
                }
            }
        } else {
            val tv = makeTextView()
            tv.text = if (isStreaming) "…" else ""
            holder.contentContainer.addView(tv)
        }
        // 引用来源
        if (msg.citations.isNotEmpty()) {
            holder.citations.visibility = View.VISIBLE
            val sb = SpannableStringBuilder()
            sb.append("来源：\n")
            msg.citations.forEachIndexed { idx, c ->
                val start = sb.length
                sb.append("[${idx + 1}] ${c.title}")
                sb.setSpan(URLSpan(c.url), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (idx < msg.citations.size - 1) sb.append("\n")
            }
            holder.citations.text = sb
            holder.citations.movementMethod = LinkMovementMethod.getInstance()
        } else {
            holder.citations.visibility = View.GONE
        }
        // 用量与费用
        val u = msg.usage
        if (u != null && (u.promptTokens > 0 || u.completionTokens > 0)) {
            holder.usage.visibility = View.VISIBLE
            val cost = if (u.costCny > 0) " · 约 ¥${"%.4f".format(u.costCny)}" else ""
            holder.usage.text =
                "↑${u.promptTokens}  ↓${u.completionTokens}" +
                    "（缓存命中 ${u.cachedTokens} · 思考 ${u.reasoningTokens}）$cost"
        } else {
            holder.usage.visibility = View.GONE
        }
        holder.copyBtn.setOnClickListener { actions.onCopy(msg) }
        holder.regenBtn.setOnClickListener { actions.onRegenerate(msg) }
        holder.branchBtn.setOnClickListener { actions.onBranch(msg) }
    }

    fun setItems(newItems: List<ChatMessage>) {
        // 注意：调用方传进来的经常就是 items 本身（MainActivity 的 messages
        // 与 adapter 共享同一个 list）。必须先快照再 clear，否则 clear 会把
        // 要拷的数据一起清空，打开任何会话都显示为空——这就是之前“点开对话
        // 还是新对话”的 bug。
        val copy = newItems.toList()
        items.clear()
        items.addAll(copy)
        expandedReasoning.clear()
        notifyDataSetChanged()
    }

    private fun dp(ctx: android.content.Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    private fun loadThumb(path: String, sizePx: Int): android.graphics.Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var sample = 1
            while (opts.outWidth / sample > sizePx || opts.outHeight / sample > sizePx) sample *= 2
            BitmapFactory.decodeFile(
                path,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (_: Exception) {
            null
        }
    }
}
