package manifest.exceptions;

import java.io.IOException;

public class TruncationRollbackFailureException extends IOException {
    public TruncationRollbackFailureException(String message){
        super(message);
    }
}
