package com.intellij.ui;

import java.awt.Color;

public class JBColor extends Color {
    private static final long serialVersionUID = 1L;

    public JBColor(Color regular, Color dark) {
        super((regular == null ? Color.BLACK : regular).getRGB(), true);
    }
}
