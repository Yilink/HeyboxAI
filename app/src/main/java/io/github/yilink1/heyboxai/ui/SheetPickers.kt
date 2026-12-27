package io.github.yilink1.heyboxai.ui

import android.app.Dialog
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yilink1.heyboxai.ai.AiUrlNormalizer
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.hook.SummaryScope

/**
 * 聊天面板配套弹窗集合：上下文范围选择、跨供应商快捷切模型、清空确认。
 */
internal object SheetPickers {

    fun showScopeSelectionDialog(
        ui: SheetUiKit,
        childDialogs: MutableList<Dialog>,
        currentScope: SummaryScope,
        postTotalComments: Int,
        onSelected: (SummaryScope) -> Unit
    ) {
        val pal = ui.pal
        ui.showModalDialog(childDialogs, widthFraction = 0.86f) { d, card ->
            card.addView(TextView(ui.activity).apply {
                text = "上下文范围"
                textSize = 16.5f
                typeface = ui.tfMedium
                setTextColor(pal.text)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = ui.dp(12) }
            })

            val maxListHeight = (ui.activity.resources.displayMetrics.heightPixels * 0.55).toInt()
            val scroll = ScrollView(ui.activity).apply {
                isVerticalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val listBox = LinearLayout(ui.activity).apply { orientation = LinearLayout.VERTICAL }

            for (scope in SummaryScope.values()) {
                val isSelected = scope == currentScope
                val row = LinearLayout(ui.activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = ui.dp(46)
                    background = ui.rounded(
                        if (isSelected) pal.selectedBg else pal.itemBg,
                        10,
                        if (isSelected) pal.selectedStroke else null
                    )
                    setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = ui.dp(8) }
                    ui.applyRipple(this, 10)
                    setOnClickListener {
                        d.dismiss()
                        onSelected(scope)
                    }
                }

                val textCol = LinearLayout(ui.activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(ui.activity).apply {
                    text = scope.label
                    textSize = 14f
                    setTextColor(if (isSelected) pal.selectedText else pal.text)
                    if (isSelected) typeface = ui.tfMedium
                })
                if (scope == SummaryScope.ALL_LOADED && postTotalComments > 0) {
                    textCol.addView(TextView(ui.activity).apply {
                        text = "全帖共 $postTotalComments 条讨论"
                        textSize = 11.5f
                        setTextColor(if (isSelected) pal.selectedText else pal.text2)
                        setPadding(0, ui.dp(2), 0, 0)
                    })
                }
                row.addView(textCol)

                if (isSelected) {
                    row.addView(ImageView(ui.activity).apply {
                        setImageDrawable(GlyphDrawable(GlyphDrawable.Kind.CHECK, pal.selectedText))
                        layoutParams = LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)).apply {
                            leftMargin = ui.dp(8)
                        }
                    })
                }
                listBox.addView(row)
            }

            scroll.addView(listBox)
            listBox.measure(
                View.MeasureSpec.makeMeasureSpec((ui.activity.resources.displayMetrics.widthPixels * 0.80).toInt(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (listBox.measuredHeight > maxListHeight) {
                scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight)
            }
            card.addView(scroll)
            card.addView(TextView(ui.activity).apply {
                text = "取消"
                textSize = 13.5f
                setTextColor(pal.text2)
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(10), 0, ui.dp(2))
                setOnClickListener { d.dismiss() }
            })
        }
    }

    fun showQuickModelSwitchDialog(
        ui: SheetUiKit,
        childDialogs: MutableList<Dialog>,
        currentModel: String,
        onModelSwitched: (providerName: String, model: String) -> Unit,
        onOpenSettings: () -> Unit
    ) {
        val pal = ui.pal
        val providers = AiConfig.getProviders(ui.activity)
            .sortedWith(compareByDescending<AiConfig.ProviderProfile> { it.pinned })
        val activeProvider = AiConfig.getActiveProvider(ui.activity)
        val activeModel = AiConfig.getActiveModelId(ui.activity).ifBlank { currentModel }

        ui.showModalDialog(childDialogs, widthFraction = 0.88f) { d, card ->
            val topRow = LinearLayout(ui.activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, ui.dp(10))
            }
            topRow.addView(TextView(ui.activity).apply {
                text = "切换模型"
                textSize = 16.5f
                typeface = ui.tfMedium
                setTextColor(pal.text)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (activeProvider != null) {
                topRow.addView(TextView(ui.activity).apply {
                    text = activeProvider.name
                    textSize = 11.5f
                    setTextColor(pal.linkBlue)
                    background = ui.rounded(pal.chipBg, 6, pal.chipStroke)
                    setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                })
            }
            card.addView(topRow)

            val hasAnyModel = providers.any { it.models.isNotEmpty() }
            if (!hasAnyModel) {
                val emptyBox = LinearLayout(ui.activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ui.rounded(pal.itemBg, 10)
                    setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = ui.dp(12) }
                }
                emptyBox.addView(TextView(ui.activity).apply {
                    text = if (providers.isEmpty()) "尚未配置服务商" else "当前服务商尚未添加模型"
                    textSize = 13.5f
                    typeface = ui.tfMedium
                    setTextColor(pal.text)
                })
                emptyBox.addView(TextView(ui.activity).apply {
                    text = "前往「设置」添加服务商并拉取或填入模型后，可在此一键跨站切换。"
                    textSize = 12f
                    setTextColor(pal.text2)
                    setPadding(0, ui.dp(4), 0, 0)
                })
                card.addView(emptyBox)
            } else {
                val maxListHeight = (ui.activity.resources.displayMetrics.heightPixels * 0.45).toInt()
                val scroll = ScrollView(ui.activity).apply {
                    isVerticalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = ui.dp(8) }
                }
                val listBox = LinearLayout(ui.activity).apply { orientation = LinearLayout.VERTICAL }

                for (p in providers) {
                    if (p.models.isEmpty()) continue
                    val headerRow = LinearLayout(ui.activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(2), ui.dp(6), ui.dp(2), ui.dp(5))
                    }
                    headerRow.addView(TextView(ui.activity).apply {
                        text = if (p.pinned) "${p.name} · 置顶" else p.name
                        textSize = 12f
                        typeface = ui.tfMedium
                        setTextColor(pal.text2)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    if (p.apiKey.isBlank() && !AiUrlNormalizer.isLocalEndpoint(p.baseUrl)) {
                        headerRow.addView(TextView(ui.activity).apply {
                            text = "未填 Key"
                            textSize = 11f
                            setTextColor(pal.danger)
                        })
                    }
                    listBox.addView(headerRow)

                    for (m in p.models) {
                        val isCurrent = activeProvider?.id == p.id && activeModel == m
                        val row = LinearLayout(ui.activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            minimumHeight = ui.dp(44)
                            background = ui.rounded(
                                if (isCurrent) pal.selectedBg else pal.itemBg,
                                10,
                                if (isCurrent) pal.selectedStroke else null
                            )
                            setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9))
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = ui.dp(6) }
                            ui.applyRipple(this, 10)
                            setOnClickListener {
                                AiConfig.setActiveModel(ui.activity, p.id, m)
                                d.dismiss()
                                onModelSwitched(p.name, m)
                            }
                        }
                        row.addView(TextView(ui.activity).apply {
                            text = m
                            textSize = 13.5f
                            setTextColor(if (isCurrent) pal.selectedText else pal.text)
                            if (isCurrent) typeface = ui.tfMedium
                            setSingleLine(true)
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        if (isCurrent) {
                            row.addView(ImageView(ui.activity).apply {
                                setImageDrawable(GlyphDrawable(GlyphDrawable.Kind.CHECK, pal.selectedText))
                                layoutParams = LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)).apply {
                                    leftMargin = ui.dp(6)
                                }
                            })
                        }
                        listBox.addView(row)
                    }
                }
                scroll.addView(listBox)
                listBox.measure(
                    View.MeasureSpec.makeMeasureSpec((ui.activity.resources.displayMetrics.widthPixels * 0.80).toInt(), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                if (listBox.measuredHeight > maxListHeight) {
                    scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight).apply {
                        bottomMargin = ui.dp(8)
                    }
                }
                card.addView(scroll)
            }

            card.addView(TextView(ui.activity).apply {
                text = "管理服务商与模型"
                textSize = 13f
                typeface = ui.tfMedium
                setTextColor(pal.linkBlue)
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(10), 0, ui.dp(2))
                setOnClickListener {
                    childDialogs.remove(d)
                    d.dismiss()
                    onOpenSettings()
                }
            })
        }
    }

    fun showClearConfirmDialog(
        ui: SheetUiKit,
        childDialogs: MutableList<Dialog>,
        onConfirm: () -> Unit
    ) {
        val pal = ui.pal
        ui.showModalDialog(childDialogs, widthFraction = 0.82f) { d, card ->
            card.addView(TextView(ui.activity).apply {
                text = "清空对话记录"
                textSize = 16f
                typeface = ui.tfMedium
                setTextColor(pal.text)
                setPadding(0, 0, 0, ui.dp(8))
            })
            card.addView(TextView(ui.activity).apply {
                text = "确定要清空本帖的所有对话记录和本地缓存吗？"
                textSize = 13.5f
                setTextColor(pal.text2)
                setPadding(0, 0, 0, ui.dp(16))
            })
            val btnRow = LinearLayout(ui.activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            btnRow.addView(ui.textButton("取消", pal.text2) { d.dismiss() })
            btnRow.addView(ui.textButton("清空", pal.danger, bold = true) {
                d.dismiss()
                onConfirm()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ui.dp(40)
                ).apply { leftMargin = ui.dp(8) }
            })
            card.addView(btnRow)
        }
    }
}
