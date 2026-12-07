using System.Runtime.InteropServices;

namespace Jarvis.Core.Security;

/// <summary>
/// OS-backed local owner verification using the native Windows Credential UI (credui.dll).
/// Prompts the Windows user to authenticate with their Windows account / PIN / Windows Hello
/// before restoring remote access from Emergency Lockdown.
/// </summary>
public static class WindowsOwnerAuth
{
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct CREDUI_INFO
    {
        public int cbSize;
        public IntPtr hwndParent;
        public string pszMessageText;
        public string pszCaptionText;
        public IntPtr hbmBanner;
    }

    [DllImport("credui.dll", CharSet = CharSet.Unicode)]
    private static extern uint CredUIPromptForWindowsCredentialsW(
        ref CREDUI_INFO pUiInfo,
        uint dwAuthError,
        ref uint pulAuthPackage,
        IntPtr pvInAuthBuffer,
        uint ulInAuthBufferSize,
        out IntPtr ppvOutAuthBuffer,
        out uint pulOutAuthBufferSize,
        ref bool pfSave,
        uint dwFlags);

    [DllImport("ole32.dll")]
    private static extern void CoTaskMemFree(IntPtr pv);

    private const uint CREDUIWIN_GENERIC = 0x1;
    private const uint CREDUIWIN_ENUMERATE_CURRENT_USER = 0x200;

    /// <summary>
    /// Prompts the local Windows owner using the native OS credential dialog.
    /// Returns true ONLY if the OS dialog completes with ERROR_SUCCESS (0).
    /// </summary>
    public static bool VerifyLocalOwner(string reason = "Verify your Windows identity to restore JARVIS remote access.")
    {
        var info = new CREDUI_INFO
        {
            cbSize = Marshal.SizeOf<CREDUI_INFO>(),
            hwndParent = IntPtr.Zero,
            pszCaptionText = "J.A.R.V.I.S. Owner Verification",
            pszMessageText = reason,
            hbmBanner = IntPtr.Zero
        };

        uint authPackage = 0;
        bool save = false;
        IntPtr outBuffer = IntPtr.Zero;
        uint outSize = 0;

        try
        {
            uint result = CredUIPromptForWindowsCredentialsW(
                ref info,
                0,
                ref authPackage,
                IntPtr.Zero,
                0,
                out outBuffer,
                out outSize,
                ref save,
                CREDUIWIN_GENERIC | CREDUIWIN_ENUMERATE_CURRENT_USER);

            return result == 0 && outSize > 0;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (outBuffer != IntPtr.Zero)
            {
                CoTaskMemFree(outBuffer);
            }
        }
    }
}
