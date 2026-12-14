package main

import "strings"

// Android attributes sockets to a UID; shared-UID packages share one rule.
// Unknown owners fail open rather than applying another app's policy.
func (e *Engine) blockUDP(info ConnectionInfo) bool {
	if info.AppUID < 0 || (info.DestinationPort == 53 && !e.cfg.BlockUDPDNS) {
		return false
	}
	for _, rule := range strings.Split(e.cfg.UDPBlockedApps, ",") {
		rule = strings.TrimSpace(rule)
		if rule == "" {
			continue
		}
		for _, pkg := range strings.Split(info.AppPackage, ",") {
			if strings.TrimSpace(pkg) == rule {
				return true
			}
		}
	}
	return false
}
