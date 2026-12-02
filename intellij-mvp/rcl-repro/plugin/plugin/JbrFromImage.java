package plugin;

import lib.Task;

/** The JBR API used by code of the image, which compiled it ahead of time. */
public class JbrFromImage implements Task {
    @Override
    public String run() {
        return lib.JbrUse.describe();
    }
}
