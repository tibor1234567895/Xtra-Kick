package com.xtrakick.app.ui.settings

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.EditTextPreferenceDialogFragmentCompat
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.getAlertDialogBuilder

class MaterialEditTextPreference : EditTextPreferenceDialogFragmentCompat() {

    private var mEditText: EditText? = null
    private val mShowSoftInputRunnable = Runnable { scheduleShowSoftInputInner() }

    override fun onBindDialogView(view: View) {
        super.onBindDialogView(view)
        mEditText = view.findViewById(android.R.id.edit)
    }

    private fun scheduleShowSoftInputInner() {
        mEditText?.let { mEditText ->
            if (mEditText.isFocused) {
                val imm = mEditText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                if (!imm.showSoftInput(mEditText, 0)) {
                    mEditText.removeCallbacks(mShowSoftInputRunnable)
                    mEditText.postDelayed(mShowSoftInputRunnable, 50)
                }
            }
        }
    }

    private var mWhichButtonClicked = 0

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        mWhichButtonClicked = DialogInterface.BUTTON_NEGATIVE
        val builder = requireContext().getAlertDialogBuilder()
            .setTitle(preference.dialogTitle)
            .setIcon(preference.dialogIcon)
            .setPositiveButton(preference.positiveButtonText, this)
            .setNegativeButton(preference.negativeButtonText, this)
        val contentView = onCreateDialogView(requireContext())
        if (contentView != null) {
            onBindDialogView(contentView)
            builder.setView(contentView)
        } else {
            builder.setMessage(preference.dialogMessage)
        }
        onPrepareDialogBuilder(builder)

        return builder.create()
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { requestInputMethod(it) }
        if (preference.key != AppConstants.PLAYER_REWIND && preference.key != AppConstants.PLAYER_FORWARD) return
        val alert = dialog as? androidx.appcompat.app.AlertDialog ?: return
        alert.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val field = mEditText ?: return@setOnClickListener
            val value = validSeekSeconds(field.text.toString())
            if (value == null) {
                field.error = preference.dialogMessage
                field.requestFocus()
            } else {
                field.setText(value.toString())
                onClick(alert, DialogInterface.BUTTON_POSITIVE)
                alert.dismiss()
            }
        }
    }

    private fun requestInputMethod(dialog: Dialog) {
        val window = dialog.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.ime())
        } else {
            scheduleShowSoftInputInner()
        }
    }

    override fun onClick(dialog: DialogInterface, which: Int) {
        mWhichButtonClicked = which
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        onDialogClosed(mWhichButtonClicked == DialogInterface.BUTTON_POSITIVE)
    }

    override fun onDestroyView() {
        mEditText?.removeCallbacks(mShowSoftInputRunnable)
        mEditText = null
        super.onDestroyView()
    }
}

internal fun validSeekSeconds(input: String?) = input?.trim()?.toIntOrNull()?.takeIf { it in 1..300 }
