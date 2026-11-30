package com.xtrakick.app.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.xtrakick.app.util.bundleOf
import coil3.asDrawable
import coil3.imageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.Disposable
import coil3.request.ImageRequest
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.databinding.DialogChatImageClickBinding
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ImageClickedDialog : BottomSheetDialogFragment() {

    companion object {
        const val REQUEST_INSERT_EMOTE = "image_clicked_insert_emote"
        const val RESULT_EMOTE_NAME = "emote_name"
        const val RESULT_NATIVE_EMOTE_ID = "native_emote_id"

        private const val IMAGE_URL = "image_url"
        private const val IMAGE_NAME = "image_name"
        private const val IMAGE_FORMAT = "image_format"
        private const val IMAGE_ANIMATED = "image_animated"
        private const val IMAGE_SOURCE = "image_source"
        private const val IMAGE_THIRD_PARTY = "image_third_party"
        private const val EMOTE_ID = "emote_id"
        private const val CAN_INSERT_EMOTE = "can_insert_emote"

        fun newInstance(
            url: String?,
            name: String?,
            format: String?,
            isAnimated: Boolean?,
            source: Int?,
            thirdParty: Boolean?,
            emoteId: String?,
            canInsertEmote: Boolean = false,
        ): ImageClickedDialog {
            val resolvedUrl = url?.takeIf { it.isNotBlank() }
                ?: emoteId?.takeIf { it.isNotBlank() }?.let { "https://files.kick.com/emotes/$it/fullsize" }
            return ImageClickedDialog().apply {
                arguments = bundleOf(
                    IMAGE_URL to resolvedUrl,
                    IMAGE_NAME to name,
                    IMAGE_FORMAT to format,
                    IMAGE_ANIMATED to isAnimated,
                    IMAGE_SOURCE to source,
                    IMAGE_THIRD_PARTY to thirdParty,
                    EMOTE_ID to emoteId,
                    CAN_INSERT_EMOTE to canInsertEmote,
                )
            }
        }
    }

    private var _binding: DialogChatImageClickBinding? = null
    private val binding get() = _binding!!
    private var imageDisposable: Disposable? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogChatImageClickBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val behavior = BottomSheetBehavior.from(view.parent as View)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        with(binding) {
            val args = requireArguments()
            val revealImage = { drawable: Drawable ->
                image.setImageDrawable(drawable)
                image.alpha = 0f
                image.scaleX = 0.92f
                image.scaleY = 0.92f
                image.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            imageDisposable?.dispose()
            imageDisposable = requireContext().imageLoader.enqueue(
                ImageRequest.Builder(requireContext()).apply {
                    data(args.getString(IMAGE_URL))
                    if (args.getBoolean(IMAGE_THIRD_PARTY)) {
                        httpHeaders(NetworkHeaders.Builder().apply {
                            add("User-Agent", "Xtra/" + BuildConfig.VERSION_NAME)
                        }.build())
                    }
                    target(
                        onSuccess = onSuccess@{
                            val ctx = context ?: return@onSuccess
                            if (!isAdded || _binding == null) return@onSuccess
                            val result = it.asDrawable(ctx.resources)
                            if (result is Animatable && args.getBoolean(IMAGE_ANIMATED) && ctx.prefs().getBoolean(AppConstants.ANIMATED_EMOTES, true)) {
                                (result as Animatable).start()
                            }
                            revealImage(result)
                        }
                    )
                }.build()
            )
            val emoteName = args.getString(IMAGE_NAME)?.takeIf { it.isNotBlank() }
            val canInsertEmote = args.getBoolean(CAN_INSERT_EMOTE, false)

            imageName.isVisible = emoteName != null
            btnCopyName.isVisible = emoteName != null
            if (emoteName != null) {
                imageName.text = emoteName
                val copyName = { copyToClipboard("emote_name", emoteName, getString(R.string.copied_username, emoteName)) }
                btnCopyName.setOnClickListener { copyName() }
                imageName.setOnClickListener { copyName() }
            }

            btnInsertEmote.isVisible = emoteName != null && canInsertEmote
            if (emoteName != null && canInsertEmote) {
                btnInsertEmote.setOnClickListener {
                    parentFragmentManager.setFragmentResult(
                        REQUEST_INSERT_EMOTE,
                        bundleOf(
                            RESULT_EMOTE_NAME to emoteName,
                            RESULT_NATIVE_EMOTE_ID to args.getString(EMOTE_ID)
                                .takeUnless { args.getBoolean(IMAGE_THIRD_PARTY) },
                        ),
                    )
                    dismissAllowingStateLoss()
                }
            }

            val sourceText = when (args.getInt(IMAGE_SOURCE, -1)) {
                Emote.PERSONAL_STV -> getString(R.string.personal_stv_emote)
                Emote.CHANNEL_STV -> getString(R.string.channel_stv_emote)
                Emote.GLOBAL_STV -> getString(R.string.global_stv_emote)
                else -> null
            }
            imageSource.isVisible = sourceText != null
            imageSource.text = sourceText
        }
    }

    private fun copyToClipboard(label: String, text: String, message: String) {
        val clipboard = ContextCompat.getSystemService(requireContext(), ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
        dismissAllowingStateLoss()
    }

    override fun onDestroyView() {
        imageDisposable?.dispose()
        imageDisposable = null
        (_binding?.image?.drawable as? Animatable)?.stop()
        _binding?.image?.animate()?.cancel()
        super.onDestroyView()
        _binding = null
    }
}
