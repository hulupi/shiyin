package app.shiyin.music;

import android.os.Bundle;
import android.view.View;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private Insets playerInsets;
    @Override public void onCreate(Bundle savedInstanceState) {
        registerPlugin(ShiyinNetwork.class);
        registerPlugin(ShiyinPlayback.class);
        registerPlugin(ShiyinFavorites.class);
        registerPlugin(ShiyinSystemBars.class);
        registerPlugin(ShiyinSmb.class);
        registerPlugin(ShiyinWebDav.class);
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawableResource(R.color.shiyin_launch_background);
        if (bridge != null) applyInsetHandling();
    }

    private static final int SAFE_AREA = WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout();

    private void applyInsetHandling() {
        View decor = getWindow().getDecorView();
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        ViewCompat.setOnApplyWindowInsetsListener(decor, (view, insets) -> {
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            view.setPadding(0, 0, 0, ime.bottom);
            updatePlayerInsets(insets.getInsets(SAFE_AREA));
            return new WindowInsetsCompat.Builder(insets)
                .setInsets(SAFE_AREA, Insets.NONE)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                .build();
        });
        ViewCompat.requestApplyInsets(decor);
    }

    // The first inset dispatch can happen before the frontend has loaded.
    void syncPlayerInsets() {
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(getWindow().getDecorView());
        if (insets != null) {
            playerInsets = null;
            updatePlayerInsets(insets.getInsets(SAFE_AREA));
        }
    }

    private void updatePlayerInsets(Insets insets) {
        if (insets.equals(playerInsets)) return;
        playerInsets = insets;
        float density = getResources().getDisplayMetrics().density;
        bridge.getWebView().evaluateJavascript(
            "document.documentElement.style.setProperty('--player-safe-top','" + (insets.top / density) + "px');"
            + "document.documentElement.style.setProperty('--player-safe-bottom','" + (insets.bottom / density) + "px');"
            + "document.documentElement.style.setProperty('--player-safe-left','" + (insets.left / density) + "px');"
            + "document.documentElement.style.setProperty('--player-safe-right','" + (insets.right / density) + "px');",
            null
        );
    }
}
