package lab;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.List;

class RingTest {
    @Test void stablePlacement(){
        var first=new Ring(List.of("a","b","c"));
        var next=new Ring(List.of("c","a","b","d"));
        int moved=0;
        for(int i=0;i<10000;i++){
            String h=Ring.hash(("part"+i).getBytes());
            var owners=first.owners(h);
            assertEquals(2,owners.size());
            assertNotEquals(owners.getFirst(),owners.getLast());
            if(!owners.equals(next.owners(h))){
                assertTrue(next.owners(h).contains("d"));
                moved++;
            }
        }
        assertTrue(moved>3000 && moved<7000);
    }
    @Test void singleNodeDoesNotCountTwice(){
        assertEquals(List.of("a"),new Ring(List.of("a")).owners("00"));
    }
}
