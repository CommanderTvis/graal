package lib;

import com.jetbrains.ReproCallbacks;

/** A callback that the image contains without code for call, so that the image runs its body from the class file. */
public final class JbrCallback implements ReproCallbacks.Callback {
    @Override
    public String call(int n) {
        return "image" + n;
    }
}
