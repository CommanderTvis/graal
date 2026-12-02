package plugin;

import lib.Api;
import lib.Task;

public class StaticCall implements Task {
    @Override
    public String run() {
        return Api.get().name();
    }
}
