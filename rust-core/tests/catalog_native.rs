use goydpi_core::catalog::audit;

#[test]
fn shared_examples() {
    let report = audit(include_bytes!("../examples.txt")).unwrap();
    assert_eq!(report.plans.len(), 4);
    assert_eq!(report.plans.values().map(Vec::len).sum::<usize>(), 7);
    assert_eq!(report.plans["split:3,7"], [(4,"zapret"),(5,"zapret2"),(6,"byedpi")]);
    assert_eq!(report.rejected.len(), 2);
}

#[test]
fn source_lines() {
    let report = audit(b"\xef\xbb\xbf# notes\r\n--split 7 ^\r\n -s3 --new --split-pos=3,7,3\r\nbad").unwrap();
    assert_eq!(report.plans["split:3,7"], [(2,"byedpi"),(2,"tpws")]);
    assert_eq!(report.rejected[0].0, 4);
}

#[test]
fn no_lossy_import() {
    for s in ["-s0","-s16385","--split-pos=--split-pos=1","--split-pos=1;echo",
              "--split-pos=sni","-s1 --filter-tcp=443","-s1,2","-s1 -s","--split-pos=1,"] {
        let r = audit(s.as_bytes()).unwrap();
        assert!(r.plans.is_empty(), "{s}");
        assert_eq!(r.rejected.len(),1);
    }
}

#[test]
fn bounds() {
    assert!(audit(&[255]).is_err());
    assert!(audit(b"-s1 ^").is_err());
    assert!(audit(&vec![0;2_000_001]).is_err());
    assert!(audit(&b"-s1\n".repeat(20001)).is_err());
}

#[test]
fn markdown_and_text_share_plans() {
    use goydpi_core::catalog::{inventory, Origin};
    let report = inventory(&["examples.txt","tests/catalog_fixture.md"]).unwrap();
    assert_eq!(report.sizes.len(),2);
    assert_eq!(report.plans.len(),4);
    let refs = &report.plans["split:1"];
    assert_eq!(refs.len(),4);
    assert_eq!(refs[2], (Origin {source:2, line:3, fragment:1},"byedpi"));
    assert_eq!(refs[3], (Origin {source:2, line:3, fragment:2},"tpws"));
    assert_eq!(report.plans["split:3,7"].last().unwrap().0.line,7);
    assert_eq!(report.rejected.len(),3);
    assert_eq!(report.rejected[2].0.line,9);
}

#[test]
fn source_limit() {
    use goydpi_core::catalog::inventory;
    assert!(inventory(&[]).is_err());
    assert!(inventory(&["examples.txt";65]).is_err());
}
