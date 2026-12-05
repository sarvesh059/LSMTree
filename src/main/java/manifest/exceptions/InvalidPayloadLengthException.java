package manifest.exceptions;

import java.io.IOException;

public class InvalidPayloadLengthException extends IOException {
    public InvalidPayloadLengthException(String message){
        super(message);
    }
}
