package lib;

public interface Greeter {
    default String hello() {
        return "hello";
    }
}
