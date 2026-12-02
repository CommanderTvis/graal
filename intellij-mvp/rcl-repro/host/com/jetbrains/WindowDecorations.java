package com.jetbrains;

import java.awt.Dialog;
import java.awt.Frame;
import java.awt.Window;
import java.util.Map;

/** The custom title bar service, with the methods of the JBR API client. */
@Service
@Provided
public interface WindowDecorations {
    void setCustomTitleBar(Frame frame, CustomTitleBar customTitleBar);

    void setCustomTitleBar(Dialog dialog, CustomTitleBar customTitleBar);

    CustomTitleBar createCustomTitleBar();

    @Provided
    interface CustomTitleBar {
        float getHeight();

        void setHeight(float height);

        Map<String, Object> getProperties();

        void putProperties(Map<String, ?> m);

        void putProperty(String key, Object value);

        float getLeftInset();

        float getRightInset();

        void forceHitTest(boolean client);

        Window getContainingWindow();
    }
}
