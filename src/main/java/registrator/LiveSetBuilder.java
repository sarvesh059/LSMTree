package registrator;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

public final class LiveSetBuilder<T> {
    private final Function<T, String> idOf;
    private final LinkedHashMap<String, T> live;

    LiveSetBuilder(Collection<T> initialElements, Function<T, String> idOf){
        this.idOf = idOf;
        this.live = new LinkedHashMap<>();
        initialElements.forEach(element -> this.live.put(idOf.apply(element), element));
    }

    boolean apply(Collection<T> elementsAdded, Collection<T> elementsRemoved){
        Set<String> removedIds = new HashSet<>();
        for(T element: elementsRemoved){
            String elementId = this.idOf.apply(element);
            if(!this.live.containsKey(elementId) || !removedIds.add(elementId)) return false;
        }

        Set<String> addedIds = new HashSet<>();
        for(T element: elementsAdded){
            String elementId = this.idOf.apply(element);
            if(this.live.containsKey(elementId) || !addedIds.add(elementId)) return false;
        }

        removedIds.forEach(this.live::remove);
        elementsAdded.forEach(element -> this.live.put(idOf.apply(element), element));
        return true;
    }

    List<T> build(){
        return List.copyOf(this.live.values());
    }
}
