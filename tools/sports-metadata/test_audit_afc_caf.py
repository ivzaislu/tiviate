import unittest

from audit_afc_caf import audit_match, valid_logo, logos, directory


class AuditTest(unittest.TestCase):
    def test_exact_identity_and_missing_logo(self):
        team = {"id": "123", "displayName": "Pakhtakor Tashkent"}
        row = audit_match([team], "Pakhtakor", ("Pakhtakor Tashkent",))
        self.assertEqual(row["espn_id"], "123")
        self.assertEqual(row["status"], "missing-directory-logo")
        self.assertEqual(audit_match([team, dict(team, id="124")], "Pakhtakor", ("Pakhtakor Tashkent",))["status"], "ambiguous")
        self.assertEqual(audit_match([team], "Pakhtakor", ("Pakhtakor",))["status"], "not-in-directory")

    def test_no_guessing_or_unapproved_urls(self):
        ok = "https://a.espncdn.com/i/teamlogos/soccer/500/123.png"
        self.assertTrue(valid_logo(ok))
        for bad in ("http://a.espncdn.com/i/teamlogos/a.png", "https://evil.example/i/teamlogos/a.png",
                    "https://u@a.espncdn.com/i/teamlogos/a.png", ok + "?key=x", ok + "#x"):
            self.assertFalse(valid_logo(bad))
        self.assertEqual(logos({"logos": [{"href": ok}, {"href": "https://evil.example/a.png"}]}), [ok])

    def test_directory_shape(self):
        self.assertEqual(directory({"sports": [{"leagues": [{"teams": [{"team": {"id": "123"}}]}]}]}), [{"id": "123"}])
