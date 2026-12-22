"""Let the dashboard own the sharing network mode."""
from alembic import op
import sqlalchemy as sa

revision = "003"
down_revision = "002"


def upgrade():
    connection = op.get_bind()
    columns = {column["name"] for column in sa.inspect(connection).get_columns("devices")}
    if "network_mode" not in columns:
        op.add_column(
            "devices",
            sa.Column(
                "network_mode", sa.String(8), nullable=False, server_default="AUTO"
            ),
        )
        connection.execute(
            sa.text("UPDATE devices SET network_mode = 'AUTO' WHERE network_mode IS NULL")
        )


def downgrade():
    op.drop_column("devices", "network_mode")
