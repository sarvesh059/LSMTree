package manifest.exceptions;

import java.io.IOException;

public class UnrecognisedRecordException extends IOException {
    public UnrecognisedRecordException(String message){
        super(message);
    }
}
