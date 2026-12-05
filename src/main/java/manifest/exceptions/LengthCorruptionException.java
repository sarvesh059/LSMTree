package manifest.exceptions;

import java.io.IOException;

public class LengthCorruptionException extends IOException {
    public LengthCorruptionException(String message){
        super(message);
    }
}
