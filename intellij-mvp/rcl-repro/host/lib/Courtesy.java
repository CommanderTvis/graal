package lib;

public interface Courtesy {
    default String please() {
        return "please from " + who();
    }

    String who();
}
