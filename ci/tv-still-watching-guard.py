"""Pure TV F-067 accessibility guard; never injects input or accesses a device."""
import re
import unittest
import xml.etree.ElementTree as ET

PACKAGE = "com.decopa.erkvision.debug"
TITLE = "Are you still watching?"
ACTIONS = {"yes, keep playing": "continue", "stop": "stop"}
COUNTDOWN = re.compile(r"Pausing in ([0-9]+)s if there's no response\.")


def owned_nodes(node):
    """Never follow a foreign-package subtree to match a merged label."""
    if node.tag != "node" or node.get("package") != PACKAGE:
        return
    yield node
    for child in node:
        yield from owned_nodes(child)


def prompt_state(root):
    """Return (remaining seconds, focused action) only for an exact owned dialog.

    Compose can expose a button label on its focusable node or an owned child.
    A clickable ancestor is not accepted if it encompasses both actions.
    The caller must separately verify active playback identity and timing.
    """
    if root is None:
        return None
    own = [n for n in root.iter("node") if n.get("package") == PACKAGE]
    if sum(n.get("text") == TITLE for n in own) != 1:
        return None
    remaining = [int(m.group(1)) for n in own
                 if (m := COUNTDOWN.fullmatch(n.get("text", "")))]
    if len(remaining) != 1 or not 1 <= remaining[0] <= 30:
        return None
    controls = {action: [] for action in ACTIONS.values()}
    for node in own:
        if (node.get("clickable") != "true" or node.get("enabled") != "true"
                or node.get("class") == "android.widget.EditText"):
            continue
        labels = {ACTIONS[value.casefold()] for child in owned_nodes(node)
                  if child.get("enabled") != "false"
                  for value in (child.get("text", ""), child.get("content-desc", ""))
                  if value.casefold() in ACTIONS}
        if len(labels) == 1:
            controls[labels.pop()].append(node)
    if any(len(nodes) != 1 for nodes in controls.values()):
        return None
    focused = [n for n in own if n.get("focused") == "true"]
    if len(focused) != 1:
        return None
    for action, nodes in controls.items():
        if focused[0] is nodes[0]:
            return remaining[0], action
    return None


def dpad_ok_allowed(root, expected_action):
    """Fail closed; never select Stop when the expected action is Continue."""
    if expected_action not in ACTIONS.values():
        raise ValueError("unknown still-watching action")
    state = prompt_state(root)
    return state is not None and state[1] == expected_action


class GuardTests(unittest.TestCase):
    def fixture(self, focus="continue", remaining="24", merged=True):
        root = ET.Element("hierarchy")
        ET.SubElement(root, "node", package=PACKAGE, text=TITLE)
        ET.SubElement(root, "node", package=PACKAGE,
                      text=f"Pausing in {remaining}s if there's no response.")
        for label, action in ACTIONS.items():
            node = ET.SubElement(root, "node", package=PACKAGE, enabled="true",
                                 clickable="true", focused=str(focus == action).lower(),
                                 attrib={"class": "android.widget.Button"})
            if merged:
                ET.SubElement(node, "node", package=PACKAGE, text=label.upper())
            else:
                node.set("text", label)
        return root

    def test_merged_and_direct_labels(self):
        for merged in (True, False):
            with self.subTest(merged=merged):
                root = self.fixture(merged=merged)
                self.assertEqual(prompt_state(root), (24, "continue"))
                self.assertTrue(dpad_ok_allowed(root, "continue"))
                self.assertFalse(dpad_ok_allowed(root, "stop"))

    def test_stop_and_no_focus(self):
        self.assertTrue(dpad_ok_allowed(self.fixture(focus="stop"), "stop"))
        self.assertIsNone(prompt_state(self.fixture(focus="none")))
        self.assertIsNone(prompt_state(None))

    def test_invalid_deadlines(self):
        for value in ("0", "31", "-1", "abc"):
            self.assertIsNone(prompt_state(self.fixture(remaining=value)))

    def test_foreign_label_and_disabled(self):
        root = self.fixture()
        root[2][0].set("package", "other.app")
        self.assertIsNone(prompt_state(root))
        root = self.fixture()
        root[2].set("enabled", "false")
        self.assertIsNone(prompt_state(root))

    def test_duplicate_action_and_focus(self):
        root = self.fixture()
        root.append(ET.fromstring(ET.tostring(root[2])))
        self.assertIsNone(prompt_state(root))
        root = self.fixture()
        root[3].set("focused", "true")
        self.assertIsNone(prompt_state(root))

    def test_unrelated_and_editable_focus(self):
        root = self.fixture()
        root[2].set("class", "android.widget.EditText")
        self.assertIsNone(prompt_state(root))
        root = self.fixture(focus="none")
        ET.SubElement(root, "node", package=PACKAGE, focused="true", text="Other")
        self.assertIsNone(prompt_state(root))

    def test_duplicate_title_and_countdown(self):
        for index in (0, 1):
            root = self.fixture()
            root.append(ET.fromstring(ET.tostring(root[index])))
            self.assertIsNone(prompt_state(root))

    def test_no_partial_label_or_unknown_action(self):
        root = self.fixture()
        root[2][0].set("text", "YES, KEEP PLAYING NOW")
        self.assertIsNone(prompt_state(root))
        with self.assertRaises(ValueError):
            dpad_ok_allowed(self.fixture(), "other")


if __name__ == "__main__":
    unittest.main()
