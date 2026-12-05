package com.hiawui.hisugarlink;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Views {
    static final int PAPER = 0xfff6f7f2, WHITE = 0xffffffff, INK = 0xff19362e,
            GREEN = 0xff19574a, MUTED = 0xff51665e,
            MINT = 0xffe2efdf, LIME = 0xffc8eda4;
    static final int MATCH = -1, WRAP = -2;
    final Context ctx;

    Views(Context context) { ctx = context; }

    int dp(float value) { return Math.round(value * ctx.getResources().getDisplayMetrics().density); }

    void pad(View v, int h, int vertical) { v.setPadding(dp(h), dp(vertical), dp(h), dp(vertical)); }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    LinearLayout column() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    LinearLayout row() {
        LinearLayout box = new LinearLayout(ctx);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    TextView text(String content, int sp, int color, boolean bold) {
        TextView view = new TextView(ctx);
        view.setText(content);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    Button button(String label, int bg, int fg, View.OnClickListener click) {
        Button button = new Button(ctx);
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setStateListAnimator(null);
        button.setTextColor(fg);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x305e9e82), shape(bg, 14), null));
        pad(button, 14, 6);
        button.setOnClickListener(click);
        return button;
    }

    void gap(LinearLayout box, int size) {
        View gap = new View(ctx);
        box.addView(gap, dp(size), dp(size));
    }

    void stretch(LinearLayout box, View child) {
        box.addView(child, new LinearLayout.LayoutParams(0, WRAP, 1));
    }
}
