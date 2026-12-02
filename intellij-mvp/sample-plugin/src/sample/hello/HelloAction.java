package sample.hello;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.diagnostic.Logger;

/** Extends a class of the IDE, which creates it by name and calls it when the action runs. */
public final class HelloAction extends AnAction {
    @Override
    public void actionPerformed(AnActionEvent event) {
        Logger.getInstance(HelloAction.class).info("Hello from the action of a loaded plugin. " + TypeWorld.describe(this, AnAction.class));
    }
}
