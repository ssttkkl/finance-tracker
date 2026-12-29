use ft_core::investment::Inputs;
use ft_store::{
    investment,
    migrate::{migrate, PostgresStartup},
    Db,
};

async fn matrix(db: Db) {
    migrate(&db, PostgresStartup::ValidateOnly).await.unwrap();
    macro_rules! check {
        ($pool:expr, $select:ident) => {{
            let mut tx = $pool.begin().await.unwrap();
            sqlx::query("INSERT INTO workspaces(id,name,created_at) VALUES
                ('a','A',CURRENT_TIMESTAMP),('b','B',CURRENT_TIMESTAMP)")
                .execute(&mut *tx).await.unwrap();
            sqlx::query("INSERT INTO accounts(id,workspace_id,name,type,active,metadata_json,created_at,updated_at) VALUES
                (1,'a','A','security',false,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                (2,'a','B','crypto',true,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                (3,'a','C','cash',true,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                (4,'b','D','security',true,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
                .execute(&mut *tx).await.unwrap();
            sqlx::query("INSERT INTO investment_events(id,workspace_id,account_id,occurred_at,record_type,record_subtype,from_ticker,to_ticker,payload,created_at) VALUES
                (1,'a',1,'2026-01-02T00:00:00.000001+08:00','trade','security','USD','A%_','{}',CURRENT_TIMESTAMP),
                (2,'a',2,'2026-01-01T16:00:00.000001Z','trade','security','a%_','USD','{}',CURRENT_TIMESTAMP),
                (3,'a',1,'2026-01-01T16:00:00Z','trade','security','A%_','USD','{}',CURRENT_TIMESTAMP),
                (4,'a',1,'2026-01-01T15:59:59.999999Z','trade','security','A%_','USD','{}',CURRENT_TIMESTAMP),
                (5,'a',1,'2026-01-02T02:00:00Z','trade','security','ABCD','USD','{}',CURRENT_TIMESTAMP),
                (6,'a',3,'2026-01-02T02:00:00Z','trade','security','A%_','USD','{}',CURRENT_TIMESTAMP),
                (7,'b',4,'2026-01-02T02:00:00Z','trade','security','A%_','USD','{}',CURRENT_TIMESTAMP)")
                .execute(&mut *tx).await.unwrap();
            let query = |cursor| Inputs {
                date_from: Some("2026-01-02".into()),
                timezone: Some("Asia/Shanghai".into()),
                ticker: Some(" A%_ ".into()),
                limit: Some("1".into()),
                cursor,
                ..Default::default()
            };
            let first = investment::$select(&mut tx,"a",0,query(None)).await.unwrap();
            assert_eq!(first.ids,[2]);
            let cursor = first.next_cursor.unwrap();
            for (scope, version, code) in [("b",0,"invalid_cursor"), ("a",1,"investment.updated")] {
                let failure = investment::$select(&mut tx,scope,version,query(Some(cursor.clone()))).await.err().unwrap();
                assert_eq!(failure.code,code);
            }
            let rest = Inputs { limit:None, ..query(Some(cursor)) };
            let second = investment::$select(&mut tx,"a",0,rest).await.unwrap();
            assert_eq!(second.ids,[1,3]);
            assert!(second.next_cursor.is_none());
            let other = investment::$select(&mut tx,"b",0,Inputs::default()).await.unwrap();
            assert_eq!(other.ids,[7]);
            sqlx::query("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<10000)
                INSERT INTO investment_events(id,workspace_id,account_id,occurred_at,record_type,record_subtype,payload,created_at)
                SELECT i+7,'b',4,'2026-03-01T00:00:00Z','trade','security','{}',CURRENT_TIMESTAMP FROM n")
                .execute(&mut *tx).await.unwrap();
            let started = std::time::Instant::now();
            let large = investment::$select(&mut tx, "b", 0, Inputs::default()).await.unwrap();
            eprintln!("10001 rows {:?} {:?}", stringify!($select), started.elapsed());
            assert_eq!(large.ids.len(), 50);
            assert!(large.next_cursor.is_some());
            assert_eq!(large.ids, (9958..=10007).rev().collect::<Vec<_>>());
            tx.rollback().await.unwrap();
        }};
    }
    match db {
        Db::Sqlite(pool) => check!(pool, sqlite_page),
        Db::Postgres(pool) => check!(pool, postgres_page),
    }
}

#[tokio::test]
async fn sqlite() {
    matrix(Db::connect("sqlite::memory:").await.unwrap()).await;
}

#[tokio::test]
#[ignore = "需要显式提供专用空白 PostgreSQL 测试库"]
async fn postgres() {
    let url = std::env::var("FT_TEST_POSTGRES_URL").unwrap();
    let options: sqlx::postgres::PgConnectOptions = url.parse().unwrap();
    assert!(options.get_database().unwrap().ends_with("_test"));
    let db = Db::connect(&url).await.unwrap();
    let Db::Postgres(pool) = &db else { panic!() };
    let name: String = sqlx::query_scalar("SELECT current_database()")
        .fetch_one(pool)
        .await
        .unwrap();
    assert!(name.ends_with("_test"));
    let empty: bool = sqlx::query_scalar(
        "SELECT NOT EXISTS (SELECT 1 FROM pg_tables WHERE schemaname=current_schema())",
    )
    .fetch_one(pool)
    .await
    .unwrap();
    assert!(empty, "需要专用空白测试库");
    matrix(db).await;
}
