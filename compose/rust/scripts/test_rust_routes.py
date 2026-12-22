"""格式化不应改变 HTTP 路由清单。"""
import unittest
from unittest.mock import patch

import rust_routes


class RouteTest(unittest.TestCase):
    def test_multiline_and_chained_handlers(self):
        source = """
        .route(
            "/test/{id}",
            get( records::read_item )
                .patch(update_item)
                .delete(delete_item),
        )
        .route("/test", post(upload).layer(axum::extract::DefaultBodyLimit::disable()))
        """
        with patch.object(rust_routes, "RUST") as path:
            path.read_text.return_value = source
            routes = rust_routes.implemented()
        self.assertEqual({k: v for k, v in routes.items() if k[1].startswith("/test")}, {
            ("GET", "/test/{id}"): "records::read_item",
            ("PATCH", "/test/{id}"): "update_item",
            ("DELETE", "/test/{id}"): "delete_item",
            ("POST", "/test"): "upload",
        })


if __name__ == "__main__":
    unittest.main()
