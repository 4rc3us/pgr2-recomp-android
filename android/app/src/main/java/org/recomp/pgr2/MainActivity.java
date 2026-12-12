package org.recomp.pgr2;

import android.os.Bundle;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import org.libsdl.app.SDLActivity;

public class MainActivity extends SDLActivity {
    private TouchControlsView touchControls;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (mLayout != null) {
            touchControls = new TouchControlsView(this);
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            );
            mLayout.addView(touchControls, lp);
        }
    }

    @Override
    protected void onPause() {
        if (touchControls != null) {
            touchControls.clearAll();
        }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && touchControls != null) {
            touchControls.clearAll();
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {
            "main"
        };
    }
}
