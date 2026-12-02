package sample.hello;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.StartupActivity;

/** Implements an interface of the IDE, which calls it through an extension point once a project is open. */
public final class HelloStartup implements StartupActivity.DumbAware {
    @Override
    public void runActivity(Project project) {
        Logger.getInstance(HelloStartup.class).info("Hello from the extension of a loaded plugin, in project " + project.getName() + ". " +
                        TypeWorld.describe(this, StartupActivity.class));
    }
}
