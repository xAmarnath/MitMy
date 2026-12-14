package dev.iqoo.capture;

import java.util.List;

/** Anchors the viewport to an exchange, even when newer exchanges are prepended. */
final class TrafficListState {
  String id = "";
  int index, offset;
  boolean valid;

  void remember(String id, int index, int offset) {
    this.id = id;
    this.index = index;
    this.offset = offset;
    valid = true;
  }

  void reset() { remember("", 0, 0); }

  int resolve(List<String> ids, boolean followNewest) {
    if (ids.isEmpty()) return -1;
    if (!valid || (followNewest && index == 0 && offset >= 0)) return 0;
    int found = ids.indexOf(id);
    return found >= 0 ? found : Math.min(index, ids.size() - 1);
  }
}
