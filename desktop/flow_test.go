package main

import (
	"context"
	"os"
	"strings"
	"testing"
)

func TestFlowImport(t *testing.T) {
	sandbox(t)
	if _, e := importStrategies("--lua-desync=multisplit:pos=3 --new --lua-desync=multisplit:pos=3 --new --lua-desync=multidisorder:pos=7;id --new --filter-udp=443 --lua-desync=multisplit:pos=8"); e != nil {
		t.Fatal(e)
	}
	if _, e := storeStrategies("flow-presets", "--dpi-desync=split --dpi-desync-split-pos=3 --new --lua-desync=multidisorder:pos=4"); e != nil {
		t.Fatal(e)
	}
	if len(availablePresets()) != len(presets)+2 {
		t.Fatal(availablePresets())
	}
	if _, e := storeStrategies("flow-presets", "--lua-init=@evil"); e == nil || !strings.Contains(readSetting("flow-presets"), "pos=4") {
		t.Fatal("overwrote good cache")
	}
}
func TestFlowRelease(t *testing.T) {
	if os.Getenv("GOY_TEST_FLOW") == "" {
		t.Skip()
	}
	sandbox(t)
	msg, e := release(context.Background(), "Flowseal/zapret-discord-youtube", true)
	if e != nil {
		t.Fatal(e)
	}
	t.Log(msg, readSetting("flow-presets"))
}
