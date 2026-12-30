package crowdwatch.sheet;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** The sentence of the safety officer's sheet that a test proves, word by word. */
@Retention(RetentionPolicy.RUNTIME)
public @interface Says {
    String value();
}
