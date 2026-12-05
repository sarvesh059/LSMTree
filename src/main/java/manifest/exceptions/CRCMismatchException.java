package manifest.exceptions;

import java.io.IOException;

public class CRCMismatchException extends IOException {
    public CRCMismatchException(String message){
        super(message);
    }
}
