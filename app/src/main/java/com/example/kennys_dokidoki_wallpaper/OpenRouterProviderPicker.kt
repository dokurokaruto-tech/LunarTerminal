package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

internal object OpenRouterProviderPicker {
    fun show(
        context: Context,
        scope: CoroutineScope,
        model: ModelMd3Item,
        onReasoningChanged: (() -> Unit)? = null,
        onFavoritesChanged: (() -> Unit)? = null,
        onSelect: (OpenRouterEndpoint?) -> Unit
    ): AppCompatDialog {
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(context, R.layout.dialog_openrouter_providers)
        val list = view.findViewById<RecyclerView>(R.id.rv_providers)
        val status = view.findViewById<TextView>(R.id.tv_provider_status)
        val progress = view.findViewById<LinearProgressIndicator>(R.id.progress_providers)
        val retry = view.findViewById<MaterialButton>(R.id.btn_provider_retry)
        val auto = view.findViewById<MaterialButton>(R.id.btn_provider_auto)
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val selectedTag = OpenRouterRouting.selected(prefs, model.id)
        view.findViewById<TextView>(R.id.tv_provider_model).text = model.name
        val reasoningRow = view.findViewById<View>(R.id.layout_provider_reasoning)
        val reasoningSwitch = view.findViewById<MaterialSwitch>(R.id.switch_provider_reasoning)
        if (model.reasoningCapability == ChatReasoningPolicy.Capability.SUPPORTED) {
            reasoningRow.visibility = View.VISIBLE
            reasoningSwitch.isChecked = ChatReasoningPolicy.Mode.fromPrefs(prefs) == ChatReasoningPolicy.Mode.ENABLED
            reasoningSwitch.setOnCheckedChangeListener { _, checked ->
                val next = if (checked) {
                    ChatReasoningPolicy.Mode.ENABLED
                } else {
                    ChatReasoningPolicy.Mode.DISABLED
                }
                ChatReasoningPolicy.save(prefs, next)
                onReasoningChanged?.invoke()
            }
            reasoningRow.setOnClickListener {
                reasoningSwitch.isChecked = !reasoningSwitch.isChecked
            }
        } else {
            reasoningRow.visibility = View.GONE
        }
        list.layoutManager = LinearLayoutManager(view.context)
        fun refreshAutoLabel() {
            val isAutoActive = prefs.getString("chat_openrouter_model", null) == model.id && selectedTag == null
            val isAutoFav = ModelFavorites.isFavorited(ModelFavorites.loadEntries(prefs), model.id, null)
            val baseText = context.getString(
                if (isAutoActive) R.string.or_provider_auto_active else R.string.or_provider_auto
            )
            auto.text = if (isAutoFav) "★ $baseText" else baseText
        }
        refreshAutoLabel()

        val dialog = AppleMusicSettingsUi.showInflatedPopup(context, view)
        var loadJob: Job? = null
        val lifecycle = (context as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                dialog.dismiss()
            }
        }
        lifecycle?.addObserver(observer)
        dialog.setOnDismissListener {
            loadJob?.cancel()
            lifecycle?.removeObserver(observer)
        }

        fun select(endpoint: OpenRouterEndpoint?) {
            dialog.dismiss()
            onSelect(endpoint)
        }

        fun load() {
            loadJob?.cancel()
            list.adapter = null
            status.setText(R.string.or_provider_loading)
            progress.show()
            retry.isEnabled = false
            loadJob = scope.launch {
                try {
                    val endpoints = OpenRouterProviders.load(context.applicationContext, model.id)
                    if (!dialog.isShowing) {
                        return@launch
                    }
                    status.text = if (endpoints.isEmpty()) {
                        context.getString(R.string.or_provider_empty)
                    } else {
                        context.getString(
                            R.string.or_provider_loaded, endpoints.size,
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                        )
                    }
                    val initialFavTags = ModelFavorites.favoriteTagsForModel(
                        ModelFavorites.loadEntries(prefs),
                        model.id
                    )
                    var adapter: OpenRouterProviderAdapter? = null
                    adapter = OpenRouterProviderAdapter(
                        endpoints = endpoints,
                        selectedTag = selectedTag,
                        favoriteTags = initialFavTags,
                        onToggleFavorite = { endpoint ->
                            val updated = ModelFavorites.toggleEntry(prefs, model.id, endpoint.tag, endpoint.name)
                            val nowFav = ModelFavorites.isFavorited(updated, model.id, endpoint.tag)
                            adapter?.updateFavoriteTags(ModelFavorites.favoriteTagsForModel(updated, model.id))
                            onFavoritesChanged?.invoke()
                            Toast.makeText(
                                context,
                                if (nowFav) "★ お気に入り登録: ${model.name} (${endpoint.name})"
                                else "お気に入り解除: ${model.name} (${endpoint.name})",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onSelect = { select(it) }
                    )
                    list.adapter = adapter
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (dialog.isShowing) {
                        status.setText(R.string.or_provider_error)
                    }
                } finally {
                    if (dialog.isShowing) {
                        progress.hide()
                        retry.isEnabled = true
                    }
                }
            }
        }

        retry.setOnClickListener { load() }
        auto.setOnClickListener { select(null) }
        auto.setOnLongClickListener {
            val updated = ModelFavorites.toggleEntry(prefs, model.id, null, null)
            val nowFav = ModelFavorites.isFavorited(updated, model.id, null)
            refreshAutoLabel()
            onFavoritesChanged?.invoke()
            Toast.makeText(
                context,
                if (nowFav) "★ お気に入り登録: ${model.name} (自動)"
                else "お気に入り解除: ${model.name} (自動)",
                Toast.LENGTH_SHORT
            ).show()
            true
        }
        view.findViewById<View>(R.id.btn_provider_back).setOnClickListener { dialog.dismiss() }
        load()
        return dialog
    }
}
