package sample;
import lombok.Getter;
@Getter
class Generated {
    private String name;
    String display() { return getName(); }
}
