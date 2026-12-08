# Localhost Admin API

## Overview

The Localhost Admin API provides a secure administrative interface that:

1. **Only accepts connections from localhost** - Cannot be accessed remotely
2. **Requires Bearer token authentication** - Must provide valid admin token
3. **Provides administrative access** - Manage users, XP, quest classes and read metrics.

This design ensures that only users with SSH access to the server (or those physically on the server) can use administrative functions.

## Configuration

### 1. Set the Admin Token

On the server, set the `LOCALHOST_ADMIN_TOKEN` environment variable:

```bash
# Generate a secure token
export LOCALHOST_ADMIN_TOKEN=$(openssl rand -hex 32)

# Or set a custom token
export LOCALHOST_ADMIN_TOKEN="your-super-secret-token-here"
```

For production deployment, add this to your systemd service or container environment:

```bash
# In systemd service file
Environment="LOCALHOST_ADMIN_TOKEN=your-token-here"

# In Docker/Podman
podman run -e LOCALHOST_ADMIN_TOKEN="your-token-here" ...
```

### 2. Restart the Application

After setting the token, restart the Homedir application to load the new configuration.

## Usage

### Direct Access (on the server)

If you're logged into the server:

```bash
# Test connection
curl -H "Authorization: Bearer your-token-here" \
  http://localhost:8080/api/localhost-admin/status

# Search users
curl -H "Authorization: Bearer your-token-here" \
  "http://localhost:8080/api/localhost-admin/users?query=alice"

# Add XP to a user
curl -X POST \
  -H "Authorization: Bearer your-token-here" \
  -H "Content-Type: application/json" \
  -d '{"amount":100,"reason":"Manual adjustment"}' \
  http://localhost:8080/api/localhost-admin/users/alice@example.com/xp
```

### Remote Access via SSH Tunnel

From your local machine, create an SSH tunnel:

```bash
# Create tunnel (replace with your server details)
ssh -i ~/.ssh/id_ed25519 -L 18080:localhost:8080 -N -f root@your-server.com

# Now you can access the API on localhost:18080
curl -H "Authorization: Bearer your-token-here" \
  http://localhost:18080/api/localhost-admin/status

# When done, close the tunnel
pkill -f "ssh.*-L 18080:localhost:8080"
```

### Using the MCP Server

The MCP server can use the localhost admin API when configured:

```bash
# Set both the API URL and the localhost token
export HOMEDIR_API_URL="http://localhost:8080"
export LOCALHOST_ADMIN_TOKEN="your-token-here"

# Run the MCP server
python3 tools/homedir-cli/mcp_server.py
```

## API Endpoints

The events, speakers, agenda and CFP endpoints were removed together with those modules (#1610).

### Status & Health

- `GET /api/localhost-admin/status` - Check API status and authentication
- `GET /api/localhost-admin/metrics` - Get platform metrics

### User Management

- `GET /api/localhost-admin/users?query=search` - List/search users
- `GET /api/localhost-admin/users/{userId}` - Get specific user
- `POST /api/localhost-admin/users/{userId}/xp` - Add/subtract XP
- `POST /api/localhost-admin/users/{userId}/quest-class` - Update quest class

**Add XP Request Body:**
```json
{
  "amount": 100,  // Positive or negative integer
  "reason": "Completed workshop presentation",
  "questClass": "DEVELOPER"  // Optional: DEVELOPER, DESIGNER, WRITER, ORGANIZER
}
```

**Update Quest Class Request Body:**
```json
{
  "questClass": "DEVELOPER"  // DEVELOPER, DESIGNER, WRITER, ORGANIZER
}
```

## Security Features

1. **Localhost-only**: The API validates that requests come from localhost (127.0.0.1, ::1, localhost)
2. **Bearer token required**: All requests must include `Authorization: Bearer TOKEN` header
3. **Token validation**: The provided token must exactly match `LOCALHOST_ADMIN_TOKEN`
4. **Logging**: All access attempts are logged with IP addresses
5. **Error messages**: Intentionally vague to prevent information disclosure

## Error Responses

```json
// Non-localhost access
{
  "error": "localhost_only",
  "message": "This endpoint only accepts connections from localhost"
}

// Missing token
{
  "error": "missing_token",
  "message": "Bearer token required"
}

// Invalid token
{
  "error": "invalid_token",
  "message": "Invalid admin token"
}

// Token not configured on server
{
  "error": "not_configured",
  "message": "Localhost admin API is not configured"
}
```

## Troubleshooting

### "localhost_only" error when using SSH tunnel

Make sure you're connecting to `localhost:PORT`, not `127.0.0.1:PORT` or the tunnel IP.

### "not_configured" error

The `LOCALHOST_ADMIN_TOKEN` environment variable is not set on the server. Set it and restart the application.

### "invalid_token" error

The token you're providing doesn't match the one configured on the server. Verify the token value.

### 401 Unauthorized

Check that you're including the `Authorization: Bearer TOKEN` header in your request.

## Best Practices

1. **Generate strong tokens**: Use `openssl rand -hex 32` or similar
2. **Store tokens securely**: Use environment variables, not config files
3. **Rotate tokens regularly**: Change the token periodically
4. **Close tunnels**: Always close SSH tunnels when done
5. **Audit logs**: Monitor server logs for unauthorized access attempts
6. **Limited exposure**: Keep the token on the server only, don't commit to git

## Production Deployment

For production, add the token to your deployment configuration:

**Systemd:**
```ini
[Service]
Environment="LOCALHOST_ADMIN_TOKEN=token-from-secrets-manager"
```

**Docker/Podman:**
```bash
podman run \
  -e LOCALHOST_ADMIN_TOKEN="$(cat /run/secrets/admin_token)" \
  ...
```

**Kubernetes:**
```yaml
env:
  - name: LOCALHOST_ADMIN_TOKEN
    valueFrom:
      secretKeyRef:
        name: homedir-secrets
        key: localhost-admin-token
```
