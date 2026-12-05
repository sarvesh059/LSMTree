package manifest.exceptions;

import java.io.IOException;

public class TruncatedRecordException extends IOException {
    public TruncatedRecordException(String message){
        super(message);
    }
}
