package com.deepseekharness.app.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.deepseekharness.app.R;

/** SSH dialogs keep their title, scrollable body and actions inside one shared Skia card. */
final class SshDialogContent {
    final View root;
    final LinearLayout body;
    final Button positive;
    final Button negative;

    SshDialogContent(Context context, String title, String positiveText, String negativeText) {
        root = LayoutInflater.from(context).inflate(R.layout.dialog_ssh, null, false);
        ((TextView) root.findViewById(R.id.sshDialogTitle)).setText(title);
        body = root.findViewById(R.id.sshDialogBody);
        positive = root.findViewById(R.id.sshDialogConfirm);
        negative = root.findViewById(R.id.sshDialogCancel);
        positive.setText(positiveText);
        if (negativeText == null) {
            negative.setVisibility(View.GONE);
            ((LinearLayout.LayoutParams) positive.getLayoutParams()).setMarginStart(0);
        } else {
            negative.setText(negativeText);
        }
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(context);
        MonetEngine.applyToViewTree(root, palette);
    }
}
