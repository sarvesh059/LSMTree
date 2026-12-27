package exception;

import java.io.IOException;

public class DirectoryFsyncException extends IOException {
    public DirectoryFsyncException(String message){
        super(message);
    }
}
