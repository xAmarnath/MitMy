package dev.iqoo.capture;

import java.util.Arrays;
import java.util.Collections;

public class TrafficListStateTest {
  static void check(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
  public static void main(String[] args) {
    TrafficListState state = new TrafficListState();
    check(state.resolve(Collections.emptyList(), true) == -1, "Initial empty load");
    state.remember("b", 1, -37);
    check(state.resolve(Arrays.asList("new", "a", "b", "c"), true) == 2, "Prepend preserves request");
    check(state.offset == -37, "Pixel offset retained");
    check(state.resolve(Arrays.asList("a", "c"), true) == 1, "Expired anchor falls back to neighbor");
    check(state.resolve(Collections.singletonList("c"), true) == 0, "Shrinking list clamps index");
    check(state.resolve(Collections.emptyList(), true) == -1 && state.id.equals("b"), "Empty async load retains anchor");
    state.remember("a", 0, 0);
    check(state.resolve(Arrays.asList("new", "a"), true) == 0, "Follow newest at top");
    check(state.resolve(Arrays.asList("new", "a"), false) == 1, "Follow disabled keeps exact request");
    state.remember("a", 0, -1);
    check(state.resolve(Arrays.asList("new", "a"), true) == 1, "Partially read first row stays anchored");
    state.reset();
    check(state.resolve(Arrays.asList("a", "b"), false) == 0 && state.offset == 0, "Filter reset goes to top");
    System.out.println("PASS: scroll anchoring, prepends, expiry, empty loads, follow-newest and reset");
  }
}
