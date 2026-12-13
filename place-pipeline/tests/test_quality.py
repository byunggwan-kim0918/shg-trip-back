from pipeline.quality import replay_ids, review_place


def place(role, claims, **updates):
    return {"active": True, "merged_into_id": None, "place_role": role, "claims": claims, "refs": ["src:1"],
            "region": "Old Island", "opening_hours_source": None, "opening_hours": None,
            "admission_fee_source": "site", "applied_fee": None, "category": "Tourist Attraction", **updates}


def fact(field, value, ref="https://operator.example/evidence", **updates):
    return {"field": field, "value": value, "source_kind": "OFFICIAL", "source_ref": ref, **updates}


def issues(record, islands=()):
    return {(reason, field): evidence for _, reason, field, evidence in review_place(record, islands)}


def test_review_does_not_equate_partial_or_stale_with_available():
    sight = place("SIGHT", [
        fact("opening_hours", {"partial": True}),
        fact("last_entry", {"stale": True, "minute": 990}),
        fact("accessibility", {"features": [{"feature":"toilet", "scope": "main building", "state": "UNKNOWN"}]})])
    got = issues(sight)
    assert all(("needs_evidence", f) in got for f in ("opening_hours","last_entry","admission_fee","accessibility"))


def test_source_conflicts_are_scoped_to_same_currency_and_admission_label():
    sight = place("SIGHT", [
        fact("admission_fee", {"label": "adult", "amount": 0, "currency": "JPY"}),
        fact("admission_fee", {"label": "adult", "amount": 7, "currency": "USD"}),
        fact("admission_fee", {"label": "child", "amount": 200, "currency": "JPY"})])
    assert ("conflicting_evidence","admission_fee") not in issues(sight)
    sight["claims"].append(fact("admission_fee", {"label": "adult", "amount": 500, "currency": "JPY"},
                                "https://museum.example/price"))
    assert ("conflicting_evidence","admission_fee") in issues(sight)


def test_mainland_conflict_and_closure_require_positive_evidence():
    lodge = place("LODGING", [fact("listing_status", {"status":"closed"}, rejected=True),
                              fact("administrative_area", {"mainland":True})])
    assert ("facts_from_rejected_page","listing_status") in issues(lodge)
    assert ("active_with_closure_evidence","listing_status") not in issues(lodge)
    assert ("confirmed_region_mismatch","administrative_area") not in issues(lodge)
    assert ("confirmed_region_mismatch","administrative_area") in issues(lodge, {"old island"})
    lodge["claims"][0]["rejected"] = False
    assert ("active_with_closure_evidence","listing_status") in issues(lodge)


def test_lodging_role_review_uses_explicit_property_evidence():
    issue = ("lodging_role_review", "lodging_type")
    embedded = fact("lodging_type", {"overnight_stay": False, "scope": "meeting_room"})
    entire = fact("lodging_type", {"overnight_stay": False, "scope": "place"})
    assert issue not in issues(place("LODGING", [embedded]))
    assert issue not in issues(place("SIGHT", [entire]))
    assert issue in issues(place("LODGING", [entire]))


def test_dated_or_scoped_closure_is_not_a_catalog_retirement_signal():
    lodge = place("LODGING", [
        fact("listing_status", {"status": "closed", "from": "2027-01-01", "through": "2027-01-31"}),
        fact("listing_status", {"status": "permanently_closed", "scope": "restaurant"}),
    ])
    assert ("active_with_closure_evidence", "listing_status") not in issues(lodge)


def test_reads_only_place_ids_from_replay_and_rejects_repeats(tmp_path):
    path = tmp_path/"replay.jsonl"
    path.write_text('{"id":"case","steps":[{"placeId":3},{"placeId":2},{"placeId":3},{"placeId":null}]}\n',encoding="utf-8")
    assert replay_ids([path]) == [2,3]
