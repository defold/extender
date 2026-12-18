using System.Runtime.InteropServices;
using System.Runtime.CompilerServices;
public static class CsExtMain
{
    [UnmanagedCallersOnly(CallConvs = new[] { typeof(CallConvCdecl) }, EntryPoint = "CsExt")]
    public static void Register() { }
}
