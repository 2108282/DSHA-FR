package com.deepseekharness.app.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.LayoutInflater;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.ColorUtils;
import androidx.core.widget.NestedScrollView;

import com.deepseekharness.app.R;

/**
 * Common entry point for application dialogs: window shape, Monet accents and custom card views.
 * Vertical cards use a heading, body and trailing action sections; bodies without an existing
 * scroll container are made scrollable here so individual dialogs need no overflow workaround.
 */
public class DshaDialogBuilder extends AlertDialog.Builder {

  private final Context context;
  private View customView;
  private boolean isCustomView = false;
  private int preferredHeightPx = 0;

  public DshaDialogBuilder(Context context) {
    super(context, R.style.Dialog_DSHA_Alert);
    this.context = context;
  }

  /**
   * Opt-in fixed target height for full-card scrolling dialogs (e.g. log viewer) so sparse content
   * keeps a centered, full-height card without affecting wrap_content dialogs.
   */
  public DshaDialogBuilder setPreferredHeight(int heightPx) {
    this.preferredHeightPx = Math.max(0, heightPx);
    return this;
  }

  @Override
  public AlertDialog.Builder setView(View view) {
    isCustomView = true;
    if (view != null && !containsModernCard(view) && view.getBackground() == null) {
      customView = wrapInCard(view);
    } else {
      customView = view;
    }
    if (customView != null) {
      prepareCardLayout(customView);
      // Existing XML cards need the same finite height budget as generated cards.
      customView = constrainHeight(customView);
    }
    return super.setView(customView);
  }

  private View constrainHeight(View content) {
    final int fixedHeight = preferredHeightPx;
    FrameLayout frame = new FrameLayout(context) {
      @Override
      protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (fixedHeight > 0) {
          int target = fixedHeight;
          if (View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
            target = Math.min(target, View.MeasureSpec.getSize(heightMeasureSpec));
          }
          super.onMeasure(widthMeasureSpec,
              View.MeasureSpec.makeMeasureSpec(Math.max(0, target), View.MeasureSpec.EXACTLY));
          return;
        }
        int maxHeight = Math.round(getResources().getDisplayMetrics().heightPixels * .86f);
        if (View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
          maxHeight = Math.min(maxHeight, View.MeasureSpec.getSize(heightMeasureSpec));
        }
        super.onMeasure(widthMeasureSpec,
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST));
      }
    };
    frame.setClipChildren(false);
    frame.setClipToPadding(false);
    frame.addView(content, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        fixedHeight > 0 ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));
    return frame;
  }

  private View wrapInCard(View content) {
    int inset = dp(context, 16);
    int innerPadding = dp(context, 20);
    FrameLayout frame = new FrameLayout(context);
    frame.setClipChildren(false);
    frame.setClipToPadding(false);
    frame.setPadding(inset, inset, inset, inset);
    ModernCardView card = new ModernCardView(context);
    card.setOrientation(ModernCardView.VERTICAL);
    card.setPadding(innerPadding, innerPadding, innerPadding, innerPadding);
    // Plain forms (SSH password / pairing code) also need a scrollable body.
    // Keep existing scroll containers intact instead of nesting a second one.
    if (!containsScrollContainer(content)) {
      NestedScrollView scroll = new NestedScrollView(context);
      scroll.setFillViewport(false);
      scroll.addView(content, new FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
      content = scroll;
    }
    card.addView(content, new android.widget.LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    frame.addView(card, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    return frame;
  }

  private void prepareCardLayout(View view) {
    // Only unwrap the single-child inset frames around the outer dialog card.
    // Never traverse forms, lists or an existing scrolling body for inner cards.
    if (view instanceof ScrollView || view instanceof NestedScrollView) return;
    if (view instanceof ModernCardView) {
      prepareCardBody((ModernCardView) view);
      return;
    }
    if (view instanceof FrameLayout) {
      FrameLayout frame = (FrameLayout) view;
      if (frame.getChildCount() == 1) prepareCardLayout(frame.getChildAt(0));
    }
  }

  private void prepareCardBody(ModernCardView card) {
    if (card.getOrientation() != LinearLayout.VERTICAL || containsScrollContainer(card)) return;

    int actionStart = card.getChildCount();
    while (actionStart > 0 && isActionSection(card.getChildAt(actionStart - 1))) {
      actionStart--;
    }
    // App cards put their heading first and one or more action rows last.
    // Cards without that structure (e.g. a loading indicator) stay unchanged.
    if (actionStart == card.getChildCount() || actionStart < 2) return;

    LinearLayout body = new LinearLayout(context);
    body.setOrientation(LinearLayout.VERTICAL);
    int bodyCount = actionStart - 1;
    for (int i = 0; i < bodyCount; i++) {
      View child = card.getChildAt(1);
      ViewGroup.LayoutParams params = child.getLayoutParams();
      card.removeViewAt(1);
      body.addView(child, params);
    }
    NestedScrollView scroll = new NestedScrollView(context);
    scroll.setFillViewport(false);
    scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
    scroll.setVerticalScrollBarEnabled(true);
    scroll.addView(body, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    // wrap_content keeps short dialogs compact; weight lets long bodies shrink
    // under the shared height limit while headings and actions retain their size.
    card.addView(scroll, 1, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
  }

  private static boolean isActionSection(View view) {
    // RadioButton/CheckBox are form fields despite inheriting from Button.
    if (view instanceof CompoundButton) return false;
    if (view instanceof Button) return true;
    if (!(view instanceof LinearLayout)) return false;
    LinearLayout group = (LinearLayout) view;
    if (group.getChildCount() == 0) return false;
    for (int i = 0; i < group.getChildCount(); i++) {
      if (!isActionSection(group.getChildAt(i))) return false;
    }
    return true;
  }

  private static boolean containsScrollContainer(View view) {
    if (view instanceof ScrollView || view instanceof NestedScrollView) return true;
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        if (containsScrollContainer(group.getChildAt(i))) return true;
      }
    }
    return false;
  }

  @Override
  public AlertDialog.Builder setView(int layoutResId) {
    View view = LayoutInflater.from(context).inflate(layoutResId, null, false);
    return setView(view);
  }

  private static boolean containsModernCard(View view) {
    if (view instanceof ModernCardView) return true;
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        if (containsModernCard(group.getChildAt(i))) return true;
      }
    }
    return false;
  }

  @Override
  public AlertDialog create() {
    AlertDialog dialog = super.create();
    Window window = dialog.getWindow();
    if (window != null) {
      window.setWindowAnimations(R.style.Animation_DSHA_Dialog);
      if (isCustomView) {
        window.setSoftInputMode(
            (window.getAttributes().softInputMode & ~WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
      } else {
        window.setBackgroundDrawable(createDialogBackground(context));
      }
    }
    dialog.setOnShowListener(ignored -> applyShownTheme(dialog));
    return dialog;
  }

  private void applyShownTheme(AlertDialog dialog) {
    MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(context);
    Window window = dialog.getWindow();
    if (window != null && !isCustomView) {
      window.setBackgroundDrawable(createDialogBackground(context));
    }

    if (isCustomView) {
      View content = dialog.getWindow() == null ? null : dialog.getWindow().getDecorView();
      if (content != null) {
        MonetEngine.applyToViewTree(content, palette);
        tintModernCards(content, palette.primaryColor, palette.isMonetActive);
      }
    }

    int primary = palette.primaryColor;
    Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
    Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
    Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
    styleDialogButton(positive, primary, true);
    styleDialogButton(negative, primary, false);
    styleDialogButton(neutral, primary, false);
    TextView title = dialog.findViewById(androidx.appcompat.R.id.alertTitle);
    if (title != null) title.setTextColor(context.getColor(R.color.text));
    TextView message = dialog.findViewById(android.R.id.message);
    if (message != null) message.setTextColor(context.getColor(R.color.text_secondary));
  }

  private static void tintModernCards(View view, int primaryColor, boolean monetActive) {
    if (view instanceof ModernCardView) {
      ((ModernCardView) view).applyDialogPalette(primaryColor, monetActive);
    }
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) {
        tintModernCards(group.getChildAt(i), primaryColor, monetActive);
      }
    }
  }

  private static GradientDrawable createDialogBackground(Context context) {
    MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(context);
    int base = context.getColor(R.color.card);
    int fill = palette.isMonetActive ? ColorUtils.blendARGB(base, palette.primaryColor, 0.035f) : base;
    int borderBase = context.getColor(R.color.line);
    int border = palette.isMonetActive ? ColorUtils.blendARGB(borderBase, palette.primaryColor, 0.22f) : borderBase;
    GradientDrawable background = new GradientDrawable();
    background.setShape(GradientDrawable.RECTANGLE);
    background.setColor(fill);
    background.setCornerRadius(dp(context, 24));
    background.setStroke(dp(context, 1), border);
    return background;
  }

  private static void styleDialogButton(Button button, int primary, boolean emphasized) {
    if (button == null) return;
    int backgroundColor = emphasized ? primary : ColorUtils.blendARGB(
        button.getContext().getColor(R.color.card), primary, 0.10f);
    int textColor = !emphasized
        ? primary
        : (ColorUtils.calculateContrast(Color.BLACK, backgroundColor)
                    >= ColorUtils.calculateContrast(Color.WHITE, backgroundColor)
            ? Color.BLACK
            : Color.WHITE);
    GradientDrawable shape = new GradientDrawable();
    shape.setShape(GradientDrawable.RECTANGLE);
    shape.setColor(backgroundColor);
    shape.setCornerRadius(dp(button.getContext(), 16));
    GradientDrawable mask = new GradientDrawable();
    mask.setShape(GradientDrawable.RECTANGLE);
    mask.setColor(Color.WHITE);
    mask.setCornerRadius(dp(button.getContext(), 16));
    button.setBackground(new RippleDrawable(
        ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x35)), shape, mask));
    button.setTextColor(textColor);
    button.setAllCaps(false);
  }

  private static int dp(Context context, int value) {
    return Math.round(value * context.getResources().getDisplayMetrics().density);
  }
}
