package io.github.opensourceupdater;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.BooleanSupplier;

final class BottomSheet extends Dialog {
    private static final int SURFACE = 0xFF1B2B22;
    private static final int ROW = 0xFF24382C;
    private static final int MINT = 0xFFA7EEC0;
    private static final int INK = 0xFF102419;
    private static final int TEXT = 0xFFF0F6F1;
    private static final int MUTED = 0xFFA9BDB0;

    private final Activity activity;
    private final LinearLayout content;
    private final LinearLayout actions;

    BottomSheet(Activity activity, String title) {
        this(activity, title, null, null);
    }

    BottomSheet(Activity activity, String title, String subtitle, Drawable icon) {
        super(activity, R.style.UpdateSheetTheme);
        this.activity = activity;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTitle(title);
        setCanceledOnTouchOutside(true);

        LinearLayout panel = column();
        GradientDrawable background = background(SURFACE, 0);
        int radius = dp(28);
        background.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        panel.setBackground(background);
        panel.setPadding(dp(22), 0, dp(22), dp(19));
        panel.setAccessibilityPaneTitle(title);
        panel.setFocusableInTouchMode(true);

        FrameLayout handle = new FrameLayout(activity) {
            private float downY;

            @Override public boolean onTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> downY = event.getRawY();
                    case MotionEvent.ACTION_UP -> {
                        float distance = event.getRawY() - downY;
                        if (distance > dp(44)) cancel();
                        else if (Math.abs(distance) < dp(8)) performClick();
                    }
                    default -> { }
                }
                return true;
            }

            @Override public boolean performClick() {
                super.performClick();
                return true;
            }
        };
        View bar = new View(activity);
        bar.setBackground(background(0xFF749082, 3));
        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(dp(37), dp(4), Gravity.CENTER);
        handle.addView(bar, barParams);
        handle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        panel.addView(handle, new LinearLayout.LayoutParams(-1, dp(30)));

        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        if (icon != null) {
            ImageView logo = new ImageView(activity);
            logo.setImageDrawable(icon);
            LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(dp(48), dp(48));
            logoParams.rightMargin = dp(12);
            header.addView(logo, logoParams);
        }
        LinearLayout heading = column();
        TextView name = text(title, 23, TEXT, true);
        name.setAccessibilityHeading(true);
        heading.addView(name);
        if (subtitle != null && !subtitle.isBlank()) heading.addView(text(subtitle, 12, MUTED, false));
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        TextView close = text("×", 24, TEXT, false);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("关闭");
        close.setBackground(ripple(ROW, 22));
        close.setOnClickListener(view -> dismiss());
        close.setFocusable(true);
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        closeParams.leftMargin = dp(10);
        header.addView(close, closeParams);
        LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(-1, -2);
        headerParams.bottomMargin = dp(16);
        panel.addView(header, headerParams);

        ScrollView scroll = new ScrollView(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int display = getResources().getDisplayMetrics().heightPixels;
                int cap = Math.round(display * .55f);
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                    cap = Math.min(cap, MeasureSpec.getSize(heightSpec));
                }
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        content = column();
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        actions = new LinearLayout(activity);
        actions.setVisibility(View.GONE);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-1, -2);
        actionParams.topMargin = dp(15);
        panel.addView(actions, actionParams);
        setContentView(panel);
        panel.requestFocus();
    }

    @Override protected void onStart() {
        super.onStart();
        Window window = getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(.55f);
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int width = Math.min(activity.getResources().getDisplayMetrics().widthPixels, dp(560));
        window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        window.setWindowAnimations(android.R.style.Animation_InputMethod);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    BottomSheet message(String value) {
        TextView message = text(value, 15, MUTED, false);
        message.setLineSpacing(dp(2), 1);
        content.addView(message);
        return this;
    }

    BottomSheet add(View view) {
        content.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return this;
    }

    BottomSheet row(String title, String subtitle, String trailing, Runnable click) {
        LinearLayout row = new LinearLayout(activity);
        row.setPadding(dp(14), dp(10), dp(13), dp(10));
        row.setMinimumHeight(dp(53));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ripple(ROW, 16));

        LinearLayout labels = column();
        labels.addView(text(title, 15, TEXT, true));
        if (subtitle != null && !subtitle.isBlank()) labels.addView(text(subtitle, 12, MUTED, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailing != null && !trailing.isBlank()) {
            TextView end = text(trailing, 13, MINT, true);
            end.setPadding(dp(8), 0, 0, 0);
            row.addView(end);
        }
        if (click != null) {
            row.setFocusable(true);
            row.setOnClickListener(view -> {
                dismiss();
                click.run();
            });
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        if (content.getChildCount() > 0) params.topMargin = dp(7);
        content.addView(row, params);
        return this;
    }

    BottomSheet action(String label, boolean primary, Runnable click) {
        return button(label, primary, () -> {
            dismiss();
            if (click != null) click.run();
        });
    }

    BottomSheet submit(String label, BooleanSupplier completed) {
        return button(label, true, () -> {
            if (completed.getAsBoolean()) dismiss();
        });
    }

    private BottomSheet button(String label, boolean primary, Runnable click) {
        TextView view = text(label, 15, primary ? INK : TEXT, true);
        view.setMinHeight(dp(48));
        view.setPadding(dp(8), dp(7), dp(8), dp(7));
        view.setGravity(Gravity.CENTER);
        view.setBackground(ripple(primary ? MINT : ROW, 16));
        view.setOnClickListener(v -> click.run());
        view.setFocusable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (actions.getChildCount() > 0) params.leftMargin = dp(9);
        actions.addView(view, params);
        actions.setVisibility(View.VISIBLE);
        return this;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView label = new TextView(activity);
        label.setText(value);
        label.setTextColor(color);
        label.setTextSize(size);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private GradientDrawable background(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private RippleDrawable ripple(int fill, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x25FFFFFF), background(fill, radius), null);
    }
}
