use goydpi_core::{api::preview_coverage, catalog::Preview};

#[test]
fn shared_conditional_contract() {
    let rows = include_str!("conditional.tsv").lines();
    assert_eq!(rows.clone().count(), 8);
    for line in rows {
        let mut fields = line.split('\t');
        let command = fields.next().unwrap();
        let port = fields.next().unwrap();
        let expected = fields.next().unwrap();
        assert_eq!(fields.next(), None);
        let coverage = preview_coverage(command.as_bytes());
        let parsed = Preview::parse(command);
        if expected == "reject" {
            assert!(parsed.is_err() && coverage.is_err());
        } else {
            let rule = parsed.unwrap();
            assert_eq!(rule.report(port).unwrap(), expected);
            assert_eq!(coverage.unwrap(), rule.coverage_report());
        }
    }
}
