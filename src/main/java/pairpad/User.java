package pairpad;

/** The logged-in person. The password hash is deliberately not part of this. */
public record User(long id, String username) implements java.io.Serializable {
}
