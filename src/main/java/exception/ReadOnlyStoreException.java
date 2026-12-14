package exception;

import java.io.IOException;

public class ReadOnlyStoreException extends IOException {
    public ReadOnlyStoreException(String message){
        super(message);
    }
}
