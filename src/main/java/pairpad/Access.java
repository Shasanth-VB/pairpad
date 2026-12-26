package pairpad;

public enum Access {
    HOST, EDIT, READ;

    public boolean canEdit() {
        return this != READ;
    }
}
