package manifest.exceptions;

import java.io.IOException;

public class ShortHeaderException extends IOException {
    public ShortHeaderException(String message){
        super(message);
    }
}
