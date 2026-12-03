import json
import tempfile
import unittest
from pathlib import Path
from tools.rokid_widget_emulator.emulator import main

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "aiui" / "revision-voice" / "app.json"
BRIDGE = "widgets/bridge-status/index"
WIFI = "widgets/wifi-connection/index"


class WidgetCommandModelTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = Path(self.tmp.name) / "state.json"

    def tearDown(self):
        self.tmp.cleanup()

    def run_cmd(self, *args):
        return main(["--state", str(self.state), *map(str, args)])

    def test_reproduces_bridge_status_position_zero_command(self):
        self.assertEqual(0, self.run_cmd("launch-widget", MANIFEST, BRIDGE, "--position", "0"))
        state = json.loads(self.state.read_text(encoding="utf-8"))
        self.assertEqual([BRIDGE], [x["path"] for x in state["layout"]])
        self.assertEqual(0, state["layout"][0]["position"])

    def test_wifi_can_be_added_as_second_widget(self):
        self.run_cmd("launch-widget", MANIFEST, BRIDGE, "--position", "0")
        self.run_cmd("launch-widget", MANIFEST, WIFI, "--position", "1")
        state = json.loads(self.state.read_text(encoding="utf-8"))
        self.assertEqual([BRIDGE, WIFI], [x["path"] for x in state["layout"]])
        self.assertEqual([0, 1], [x["position"] for x in state["layout"]])

    def test_unregistered_widget_is_rejected(self):
        self.assertEqual(2, self.run_cmd("launch-widget", MANIFEST, "widgets/not-registered/index", "--position", "1"))
        self.assertFalse(self.state.exists())


if __name__ == "__main__":
    unittest.main()
