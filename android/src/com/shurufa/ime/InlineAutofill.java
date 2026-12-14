package com.shurufa.ime;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InlineSuggestion;
import android.view.inputmethod.InlineSuggestionsRequest;
import android.view.inputmethod.InlineSuggestionsResponse;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.inline.InlineContentView;
import android.widget.inline.InlinePresentationSpec;

import androidx.autofill.inline.UiVersions;
import androidx.autofill.inline.v1.InlineSuggestionUi;

import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/** API 30+. Android renders and handles taps on the contents of each suggestion. */
@TargetApi(30)
final class InlineAutofill {
    private static final int LIMIT = 3, WIDTH = 198, HEIGHT = 40;

    static InlineSuggestionsRequest request(Context context) {
        float dp=context.getResources().getDisplayMetrics().density;
        Bundle style=UiVersions.newStylesBuilder().addStyle(InlineSuggestionUi.newStyleBuilder().build()).build();
        InlinePresentationSpec spec=new InlinePresentationSpec.Builder(
                new Size(Math.round(64*dp),Math.round(32*dp)),
                new Size(Math.round(WIDTH*dp),Math.round(HEIGHT*dp))).setStyle(style).build();
        return new InlineSuggestionsRequest.Builder(Collections.singletonList(spec))
                .setMaxSuggestionCount(LIMIT).build();
    }

    static boolean empty(InlineSuggestionsResponse response) {
        return response==null || response.getInlineSuggestions().isEmpty();
    }

    static boolean show(FullHand host, KeyboardView keyboard, InlineSuggestionsResponse response,
                        BooleanSupplier valid, Runnable dismiss) {
        final FrameLayout slot=host.inlineBar();
        Context context=slot.getContext();
        float dp=context.getResources().getDisplayMetrics().density;
        LinearLayout row=new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(keyboard.keyboardColor());
        HorizontalScrollView scroll=new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout cells=new LinearLayout(context);
        cells.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(cells,new FrameLayout.LayoutParams(-2,-1));
        row.addView(scroll,new LinearLayout.LayoutParams(0,-1,1));
        TextView close=new TextView(context);
        close.setContentDescription("关闭自动填充建议");
        close.setText("×");
        close.setTextSize(23);
        close.setTextColor(keyboard.hintColor());
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (valid.getAsBoolean()) dismiss.run(); }
        });
        row.addView(close,new LinearLayout.LayoutParams(Math.round(48*dp),-1));

        List<InlineSuggestion> suggestions=response.getInlineSuggestions();
        int started=0;
        for (int i=0; i<Math.min(LIMIT,suggestions.size()); i++) {
            InlineSuggestion suggestion=suggestions.get(i);
            try {
                InlinePresentationSpec spec=suggestion.getInfo().getInlinePresentationSpec();
                int width=Math.min(Math.round(WIDTH*dp),spec.getMaxSize().getWidth());
                int height=Math.min(Math.round(HEIGHT*dp),spec.getMaxSize().getHeight());
                if (width<1 || height<1 || width<spec.getMinSize().getWidth()
                        || height<spec.getMinSize().getHeight()) continue;
                FrameLayout cell=new FrameLayout(context);
                cell.setVisibility(View.GONE);
                LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(width,height);
                params.setMarginStart(Math.round(6*dp));
                cells.addView(cell,params);
                suggestion.inflate(context,new Size(width,height),context.getMainExecutor(),
                        new java.util.function.Consumer<InlineContentView>() {
                    public void accept(InlineContentView content) {
                        if (content==null || !valid.getAsBoolean() || content.getParent()!=null) return;
                        cell.addView(content,new FrameLayout.LayoutParams(-1,-1));
                        cell.setVisibility(View.VISIBLE);
                        // Never cover the header with an empty loading strip.
                        if (row.getParent()==null) {
                            slot.addView(row,new FrameLayout.LayoutParams(-1,-1));
                            slot.setVisibility(View.VISIBLE);
                        }
                    }
                });
                started++;
            } catch (RuntimeException unavailable) {
                // A single malformed or disconnected provider must not stop typing.
            }
        }
        return started>0;
    }

    private InlineAutofill() { }
}
