package com.findit.ui;

import javafx.scene.Scene;

/**
 * Manages theme application — currently supports "dark" and "light".
 */
public final class AppTheme {

    public static final String BASE_CSS  = "/com/findit/styles/base.css";
    public static final String DARK_CSS  = "/com/findit/styles/dark.css";
    public static final String LIGHT_CSS = "/com/findit/styles/light.css";

    private AppTheme() {}

    /** Applies the shared layout first, then the chosen theme on top of it. */
    public static void apply(Scene scene, String theme) {
        scene.getStylesheets().clear();
        add(scene, BASE_CSS);
        add(scene, "light".equalsIgnoreCase(theme) ? LIGHT_CSS : DARK_CSS);
    }

    private static void add(Scene scene, String css) {
        var url = AppTheme.class.getResource(css);
        if (url != null) scene.getStylesheets().add(url.toExternalForm());
    }

    public static void apply(Scene scene) {
        apply(scene, com.findit.util.Settings.get().theme());
    }
}
