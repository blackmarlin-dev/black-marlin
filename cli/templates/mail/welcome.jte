@param String name
@param String verifyUrl
<!doctype html>
<html lang="en">
<body style="margin:0;padding:24px;background:#f5f7fa;font-family:Helvetica,Arial,sans-serif;color:#1f2937;line-height:1.5">
  <div style="max-width:560px;margin:0 auto;background:#ffffff;border:1px solid #dde3ec;border-radius:8px;padding:28px">
    <h1 style="margin:0 0 12px;font-size:20px">Welcome, ${name}</h1>
    <p style="margin:0 0 20px">Your account is ready. Verify your email address so we know it's really you.</p>
    <p style="margin:0 0 24px"><a href="${verifyUrl}" style="display:inline-block;background:#1d4ed8;color:#ffffff;padding:10px 18px;border-radius:6px;text-decoration:none;font-weight:600">Verify your email</a></p>
    <p style="margin:0;color:#4a5568;font-size:13px">If you didn't sign up, you can ignore this email.</p>
  </div>
</body>
</html>
